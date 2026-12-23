package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/credentials/insecure"
	"log/slog"
	"net"
	"os"
	"os/signal"
	pb "routiva/collector/gen"
	"routiva/collector/internal/audit"
	"routiva/collector/internal/engine"
	"routiva/collector/internal/server"
	"routiva/collector/internal/spool"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"time"
)

func env(k, d string) string {
	if s := os.Getenv(k); s != "" {
		return s
	}
	return d
}
func number(k string, d int) int {
	v, err := strconv.Atoi(env(k, strconv.Itoa(d)))
	if err != nil || v < 1 {
		panic("invalid " + k)
	}
	return v
}
func health() error {
	address := env("COLLECTOR_LISTEN", "unix:///run/routiva/collector.sock")
	if !strings.HasPrefix(address, "unix://") {
		return fmt.Errorf("CLI health supports local UDS only")
	}
	c, err := grpc.NewClient(address, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		return err
	}
	defer c.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	r, err := pb.NewCollectorClient(c).Health(ctx, &pb.HealthRequest{})
	if err != nil {
		return err
	}
	return json.NewEncoder(os.Stdout).Encode(r)
}
func run() (runErr error) {
	if len(os.Args) > 1 && os.Args[1] == "--health" {
		return health()
	}

	slog.SetDefault(slog.New(slog.NewJSONHandler(os.Stdout, nil)))
	auditLog, err := audit.Open(env("COLLECTOR_LOG_PATH", "/var/log/routiva/collector.log"), int64(number("COLLECTOR_LOG_MAX_MIB", 100))*1024*1024, number("COLLECTOR_LOG_FILES", 10))
	if err != nil {
		return fmt.Errorf("open collector audit log: %w", err)
	}
	defer auditLog.Close()
	defer func() {
		if runErr != nil {
			auditLog.Event(slog.LevelError, "COLLECTOR_FAILED", "Collector failed", "error", runErr)
		}
	}()
	auditLog.Event(slog.LevelInfo, "STARTING", "Collector starting", "protocol_version", 1)
	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer cancel()
	address := env("COLLECTOR_LISTEN", "unix:///run/routiva/collector.sock")
	network := "unix"
	endpoint := strings.TrimPrefix(address, "unix://")
	var options []grpc.ServerOption
	if strings.HasPrefix(address, "tcp://") {
		network = "tcp"
		endpoint = strings.TrimPrefix(address, "tcp://")
		cert, err := tls.LoadX509KeyPair(os.Getenv("COLLECTOR_TLS_CERT"), os.Getenv("COLLECTOR_TLS_KEY"))
		if err != nil {
			return err
		}
		ca, err := os.ReadFile(os.Getenv("COLLECTOR_TLS_CA"))
		if err != nil {
			return err
		}
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM(ca) {
			return fmt.Errorf("invalid CA")
		}
		options = append(options, grpc.Creds(credentials.NewTLS(&tls.Config{Certificates: []tls.Certificate{cert}, ClientCAs: pool, ClientAuth: tls.RequireAndVerifyClientCert, MinVersion: tls.VersionTLS12})))
	} else if !strings.HasPrefix(address, "unix://") {
		return fmt.Errorf("use unix:// or tcp://")
	}
	// A filesystem lock prevents two local collectors from racing over a stale socket.
	if network == "unix" {
		lock, err := os.OpenFile(endpoint+".lock", os.O_CREATE|os.O_RDWR, 0600)
		if err != nil {
			return err
		}
		defer lock.Close()
		if err = syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
			return fmt.Errorf("collector socket is owned: %w", err)
		}
		if info, err := os.Lstat(endpoint); err == nil {
			if info.Mode()&os.ModeSocket == 0 {
				return fmt.Errorf("refusing to remove non-socket %s", endpoint)
			}
			conn, err := net.DialTimeout("unix", endpoint, time.Second)
			if err == nil {
				conn.Close()
				return fmt.Errorf("socket already serving")
			}
			if err = os.Remove(endpoint); err != nil {
				return err
			}
		}
	}
	listener, err := net.Listen(network, endpoint)
	if err != nil {
		return err
	}
	defer listener.Close()
	auditLog.Event(slog.LevelInfo, "SOCKET_READY", "gRPC listener ready", "address", address)
	if network == "unix" {
		if err = os.Chmod(endpoint, 0660); err != nil {
			return err
		}
	}
	socket, err := engine.OpenSocket()
	if err != nil {
		return fmt.Errorf("ICMP socket: %w (check ping_group_range)", err)
	}
	auditLog.Event(slog.LevelInfo, "ICMP_READY", "ICMP socket opened")
	defer socket.Close()
	g := grpc.NewServer(append(options, grpc.MaxRecvMsgSize(4<<20))...)
	defer g.Stop()
	var reconfigure atomic.Bool
	bootstrap := &configuredServer{
		start: make(chan limits),
		ready: make(chan struct{}),
		restart: func() {
			reconfigure.Store(true)
			cancel()
		},
	}
	pb.RegisterCollectorServer(g, bootstrap)
	served := make(chan error, 1)
	go func() { served <- g.Serve(listener) }()
	select {
	case bootstrap.active = <-bootstrap.start:
	case err = <-served:
		return err
	case <-ctx.Done():
		return nil
	}
	cfg := bootstrap.active
	queue, err := spool.Open(env("COLLECTOR_SPOOL_PATH", "/var/lib/routiva/queue.db"), int64(cfg.spool)<<20, time.Duration(cfg.age)*time.Hour)
	if err != nil {
		return fmt.Errorf("open persistent queue: %w", err)
	}
	defer queue.Close()
	e := engine.New(queue.ID, socket, cfg.buffer)
	s := server.New(e, cfg.batch, 0, time.Duration(cfg.flush)*time.Millisecond)
	s.Audit = auditLog
	s.Queue = queue
	auditLog.Event(slog.LevelInfo, "LIMITS", "Collector limits configured", "collector_id", e.ID, "max_batch_size", s.BatchSize, "spool_max_bytes", queue.MaxBytes, "spool_max_age_hours", queue.MaxAge.Hours(), "flush_ms", s.Flush.Milliseconds(), "result_buffer_capacity", cap(e.Results), "ack_timeout_ms", 30000)
	bootstrap.delegate.Store(s)
	close(bootstrap.ready)
	engineDone := make(chan struct{})
	go func() { e.Run(ctx); close(engineDone) }()
	batchCtx, stopBatch := context.WithCancel(context.Background())
	defer stopBatch()
	batchDone := make(chan struct{})
	go func() { defer close(batchDone); s.Run(batchCtx) }()
	defer func() { stopBatch(); <-batchDone }()
	shutdownDone := make(chan struct{})
	go func() {
		defer close(shutdownDone)
		<-ctx.Done()
		auditLog.Event(slog.LevelInfo, "SHUTDOWN_REQUESTED", "Collector shutdown requested", "collector_id", e.ID)
		<-engineDone
		auditLog.Event(slog.LevelInfo, "ENGINE_STOPPED", "Collection engine stopped", "collector_id", e.ID)
		// Keep the result stream available briefly to acknowledge the final batches.
		time.Sleep(s.Flush)
		deadline := time.Now().Add(5 * time.Second)
		for s.Buffered() > 0 && time.Now().Before(deadline) {
			time.Sleep(50 * time.Millisecond)
		}
		if n := s.Buffered(); n > 0 {
			slog.Warn("shutdown with queued results (persisted batches retained)", "buffer_units", n)
			auditLog.Event(slog.LevelWarn, "SHUTDOWN_UNCONFIRMED", "Unacknowledged batches remain on disk", "collector_id", e.ID, "buffer_units", n)
		}
		stopBatch()
		g.Stop()
	}()
	slog.Info("collector started", "collector_id", e.ID, "listen", address)
	err = <-served
	stopping := ctx.Err() != nil
	cancel()
	<-shutdownDone
	<-engineDone
	stopBatch()
	<-batchDone
	auditLog.Event(slog.LevelInfo, "SHUTDOWN_COMPLETED", "Collector server stopped", "collector_id", e.ID, "remaining_buffer_units", s.Buffered(), "error", err)
	if reconfigure.Load() {
		return errReconfigure
	}
	if stopping {
		return nil
	}
	return err
}
var errReconfigure = fmt.Errorf("collector limits changed")

func main() {
	err := run()
	for err == errReconfigure {
		err = run()
	}
	if err != nil {
		slog.Error("collector stopped", "error", err)
		os.Exit(1)
	}
}
