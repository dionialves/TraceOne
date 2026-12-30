package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationService;
import br.com.scriptping.aggregation.MinuteAggregationService.HistoryTier;
import br.com.scriptping.aggregation.MinuteAggregationService.HistoryLayout;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import static br.com.scriptping.availability.IndicatorDeltas.Sample;

/** One consistent slice of the history, shared by every relative window. */
@Service
public class IndicatorProjection {
    static final List<AvailabilityPeriod> PERIODS = AvailabilityDashboard.MINUTES.stream()
        .sorted().map(AvailabilityPeriod::of).toList();
    static final String COLUMNS = "bucket_at,host_id,target,healthy,degraded,lost,errors,latency_sum,last_sample_at,valid_minutes";
    private final JdbcTemplate db;
    private final MinuteAggregationService history;
    private final PacketLossPolicy policy;

    public IndicatorProjection(JdbcTemplate db, MinuteAggregationService history, PacketLossPolicy policy) {
        this.db=db;
        this.history=history;
        this.policy=policy;
    }

    record State(boolean enabled, int batchSize, int pauseMs, int timeoutSeconds, long revision,
                 long loadedFrom, long through, Long updated, long rows, long duration, long liveRevision, long batchId) {
        String version() { return through+"-"+liveRevision+"-"+revision; }
    }

    State state(boolean lock) {
        return db.queryForObject("SELECT enabled,batch_size,pause_ms,timeout_seconds,revision,loaded_from,"
            +"through_at,updated_at,source_rows,duration_ms,live_revision,batch_id FROM indicator_service WHERE id=1"+(lock?" FOR UPDATE":""),
            (rs,n) -> new State(rs.getBoolean(1),rs.getInt(2),rs.getInt(3),rs.getInt(4),rs.getLong(5),
                rs.getLong(6),rs.getLong(7),rs.getObject(8,Long.class),rs.getLong(9),rs.getLong(10),rs.getLong(11),rs.getLong(12)));
    }

    private List<Sample> read(List<HistoryTier> tiers,long from,long to,int limit) {
        var samples=new ArrayList<Sample>();
        for (var tier : tiers) {
            long lower=Math.max(from,tier.from()), upper=Math.min(to,tier.to());
            if (lower>=upper) continue;
            // Finish the entire timestamp so a restart cannot strand hosts sharing a bucket.
            String order=limit==0?"":" ORDER BY bucket_at DESC FETCH FIRST "+(limit-samples.size())+" ROWS WITH TIES";
            samples.addAll(db.query("SELECT "+COLUMNS+" FROM ping_aggregate_history WHERE resolution=? "
                +"AND bucket_at>=? AND bucket_at<?"+order,IndicatorDeltas::sample,tier.resolution(),lower,upper));
            if (limit>0 && samples.size()>=limit) break;
        }
        return samples;
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ,timeout=30)
    public int step() { return step(Integer.MAX_VALUE,10); }

    @Transactional(isolation=Isolation.REPEATABLE_READ,timeout=30)
    public int step(int batchLimit,int windowMinutes) {
        long started=System.currentTimeMillis();
        var state=state(true);
        if (!state.enabled()) return -1;
        boolean postgres=Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>) c ->
            c.getMetaData().getDatabaseProductName().equals("PostgreSQL")));
        if (postgres) db.execute("SET LOCAL statement_timeout = '"+state.timeoutSeconds()+"s'");
        int effective=Math.min(batchLimit,state.batchSize());
        long complete=history.progress().completeThrough();
        if (complete==0 || !history.historyReady()) return -1;
        long previous=state.through()==0?complete:state.through();
        long floor=state.through()==0?complete:state.loadedFrom();
        // A short live step always takes priority over the next historical slice.
        long end=Math.min(complete,previous+60_000);
        if (end<previous) throw new IllegalStateException("Aggregation checkpoint moved backwards");
        var layout=history.historyLayout();
        var tiers=layout.tiers();
        var changes=new IndicatorDeltas(policy);
        var late=db.query("SELECT "+COLUMNS+" FROM indicator_late ORDER BY revision FETCH FIRST "
            +effective+" ROWS WITH TIES",IndicatorDeltas::sample);
        if (!late.isEmpty()) {
            db.update("DELETE FROM indicator_late WHERE revision <= (SELECT MAX(revision) FROM "
                +"(SELECT revision FROM indicator_late ORDER BY revision LIMIT ?) l)",effective);
        }
        // Drain a backlog before moving either edge past an unapplied correction.
        if (late.size()>=effective) end=previous;
        var live=read(tiers,previous,end,0);
        long lower=floor;
        List<Sample> older=List.of();
        if (previous==end && late.isEmpty()) {
            // A promotion between two reverse scans can merge a block across
            // the checkpoint. Repair the partial edge before reading it again.
            if (layout.start(floor)>floor) {
                lower=layout.start(floor);
            } else for (var p : PERIODS) {
                long target=layout.start(p.from(end));
                if (target>=floor) continue;
                // Never order the whole requested history. Probe one timestamp
                // per physical source to jump over gaps, then read a short slice.
                lower=target;
                for (var tier:tiers) {
                    long from=Math.max(target,tier.from()), to=Math.min(floor,tier.to());
                    if (from>=to) continue;
                    long span=Math.max(tier.resolution(),windowMinutes*60_000L);
                    long left=Math.max(from,Math.floorDiv(to-span,tier.resolution())*tier.resolution());
                    older=read(tiers,left,to,effective);
                    if (older.isEmpty() && left>from) {
                        Long last=history.historyEdge(tier.resolution(),from,left,true);
                        if (last==null) continue;
                        to=Math.min(left,last+tier.resolution());
                        left=Math.max(from,Math.floorDiv(to-span,tier.resolution())*tier.resolution());
                        older=read(tiers,left,to,effective);
                    }
                    if (!older.isEmpty()) {
                        lower=older.size()<effective?left:older.getLast().at();
                        break;
                    }
                }
                break;
            }
            if (lower==floor && state.through()!=0) return -1;
        }
        live.forEach(changes::observe);
        older.forEach(changes::observe);
        for (var s:late) if (s.at()>=floor && s.at()<previous) changes.observe(s);
        var starts=new HashMap<Integer,Long>();
        db.query("SELECT period_minutes,start_at FROM indicator_window",rs->{
            starts.put(rs.getInt(1),rs.getLong(2));
        });
        var windows=new ArrayList<Object[]>();
        for (var p:PERIODS) {
            long start=layout.start(p.from(end));
            long old=Math.max(floor,starts.getOrDefault(p.minutes(),previous));
            long next=Math.max(lower,start);
            for (var s:late) if (s.at()>=old && s.at()<previous) changes.apply(p,s,false);
            if (next>old) expire(layout,changes,p,old,next,previous);
            for (var s:live) if (s.at()>=next) changes.apply(p,s,false);
            for (var s:older) if (s.at()>=next && s.at()<old) changes.apply(p,s,false);
            windows.add(new Object[]{p.minutes(),start});
        }
        changes.flush(db,postgres);
        db.update("DELETE FROM indicator_window");
        db.batchUpdate("INSERT INTO indicator_window(period_minutes,start_at) VALUES(?,?)",windows);
        long now=System.currentTimeMillis();
        long batch=state.batchId()+1;
        long rows=older.size()+live.size()+late.size();
        String stage=end>previous?"LIVE":late.isEmpty()?"HISTORY":"LATE";
        db.update("""
            UPDATE indicator_service SET loaded_from=?,through_at=?,updated_at=?,source_rows=?,duration_ms=?,
                live_revision=?,batch_id=? WHERE id=1
            """,lower,end,now,rows,now-started,late.isEmpty()?state.liveRevision():batch,batch);
        db.update("""
            INSERT INTO indicator_execution(batch_id,finished_at,stage,duration_ms,source_rows,hosts,indicators)
            VALUES(?,?,?,?,?,?,?)
            """,batch,now,stage,now-started,rows,changes.hosts(),changes.indicators());
        db.update("DELETE FROM indicator_execution WHERE batch_id<=?",batch-100);
        return state.pauseMs();
    }

    private void expire(HistoryLayout layout,IndicatorDeltas changes,AvailabilityPeriod p,long old,long next,long previous) {
        var tiers=layout.tiers();
        if (layout.start(old)==old) {
            for (var s:read(tiers,old,next,0)) changes.apply(p,s,true);
            return;
        }
        // A retention cut may have swallowed the old left edge. Replace that
        // partial point using complete retained blocks instead of interpolating.
        long bucket=changes.bucket(p,old);
        var removed=db.query("SELECT "+COLUMNS+" FROM ping_trend WHERE period_minutes=? AND bucket_at=?",
            IndicatorDeltas::sample,p.minutes(),bucket);
        for (var s:removed) changes.apply(p,s,true);
        long stop=Math.min(previous,policy.split(p.intervals(old,previous)).getFirst().to());
        for (var s:read(tiers,next,stop,0)) changes.apply(p,s,false);
        for (var s:read(tiers,stop,next,0)) changes.apply(p,s,true);
    }
}
