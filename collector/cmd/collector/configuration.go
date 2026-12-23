package main

import (
	"context"
	"fmt"
	"strconv"
	"strings"
	"sync/atomic"

	pb "routiva/collector/gen"
	"routiva/collector/internal/server"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type limits struct {
	spool, age, buffer, batch, flush int
}

func parseLimits(header string) (limits, error) {
	fields := strings.Split(header, ",")
	maximum := [...]int{65536, 48, 1000000, 5000, 60000}
	if len(fields) != len(maximum) {
		return limits{}, fmt.Errorf("missing collector settings")
	}
	var values [5]int
	for i, field := range fields {
		n, err := strconv.Atoi(field)
		if err != nil || n < 1 || n > maximum[i] {
			return limits{}, fmt.Errorf("invalid collector setting %d", i)
		}
		values[i] = n
	}
	return limits{values[0], values[1], values[2], values[3], values[4]}, nil
}

// Compose probes Health before Spring starts. Only the authenticated application
// stream can supply the limits needed to open the queue and start the engine.
type configuredServer struct {
	pb.UnimplementedCollectorServer
	start chan limits
	ready chan struct{}
	active limits
	delegate atomic.Pointer[server.Server]
	restart context.CancelFunc
}

func (s *configuredServer) Health(ctx context.Context, request *pb.HealthRequest) (*pb.HealthReply, error) {
	if running := s.delegate.Load(); running != nil {
		return running.Health(ctx, request)
	}
	return &pb.HealthReply{ProtocolVersion: 1, Metrics: map[string]float64{"waiting_for_settings": 1}}, nil
}

func (s *configuredServer) Connect(stream pb.Collector_ConnectServer) error {
	headers := metadata.ValueFromIncomingContext(stream.Context(), "x-routiva-limits")
	if len(headers) != 1 {
		return status.Error(codes.FailedPrecondition, "collector settings required")
	}
	cfg, err := parseLimits(headers[0])
	if err != nil {
		return status.Error(codes.InvalidArgument, err.Error())
	}
	select {
	case s.start <- cfg:
	case <-s.ready:
	case <-stream.Context().Done():
		return stream.Context().Err()
	}
	select {
	case <-s.ready:
	case <-stream.Context().Done():
		return stream.Context().Err()
	}
	if cfg != s.active {
		s.restart()
		return status.Error(codes.Unavailable, "restarting collector with updated limits")
	}
	return s.delegate.Load().Connect(stream)
}
