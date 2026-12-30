package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationService;
import br.com.scriptping.aggregation.MinuteAggregationService.Key;
import br.com.scriptping.zabbix.Host;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import static br.com.scriptping.availability.AvailabilityCalculation.*;

@Service
public class IndicatorReader {
    private final JdbcTemplate db;
    private final IndicatorProjection projection;
    private final MinuteAggregationService history;
    private final PacketLossPolicy policy;
    private final PacketLossAnalysisService analysis;

    public IndicatorReader(JdbcTemplate db, IndicatorProjection projection, MinuteAggregationService history,
                           PacketLossPolicy policy, PacketLossAnalysisService analysis) {
        this.db=db;
        this.projection=projection;
        this.history=history;
        this.policy=policy;
        this.analysis=analysis;
    }

    private record Endpoint(long first,long last,long valid) {}

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ,timeout=6)
    public AvailabilityCalculation read(List<Host> hosts,int minutes,boolean graph) {
        var state=projection.state(false);
        long end=state.through();
        if (end==0) return null;
        var starts=db.queryForList("SELECT start_at FROM indicator_window WHERE period_minutes=?",Long.class,minutes);
        if (starts.isEmpty() || starts.getFirst()<state.loadedFrom()) return null;
        long start=starts.getFirst();
        var period=AvailabilityPeriod.of(minutes);
        var intervals=history.availableIntervals(policy.split(period.intervals(start,end)));
        var selected=new HashSet<Key>();
        for (var h:hosts) selected.add(new Key(h.id(),h.ip()));
        var endpoints=new HashMap<Key,Endpoint>();
        var segments=new HashMap<Key,List<Observation>>();
        if (!selected.isEmpty()) {
            var args=new ArrayList<Object>();
            String filter=filter(selected,args);
            db.query("SELECT host_id,target,first_at,last_at,valid_at FROM indicator_endpoint WHERE "+filter,
                rs -> {
                    endpoints.put(new Key(rs.getString(1),rs.getString(2)),
                        new Endpoint(rs.getLong(3),rs.getLong(4),rs.getLong(5)));
                },args.toArray());
            args.addFirst(minutes);
            db.query("SELECT policy_at,host_id,target,healthy,degraded,lost,errors,latency_sum,last_sample_at,"
                +"valid_minutes FROM availability_indicator WHERE period_minutes=? AND "+filter,rs -> {
                    var s=IndicatorDeltas.sample(rs,0);
                    segments.computeIfAbsent(s.key(),k->new ArrayList<>()).add(s.counts());
                },args.toArray());
        }
        long now=System.currentTimeMillis();
        long recent=end-policy.current().number("window")*60_000L;
        var rows=new HashMap<String,HostPeriod>();
        long earliest=end;
        for (var host:hosts) {
            var key=new Key(host.id(),host.ip());
            var parts=segments.getOrDefault(key,List.of());
            var total=parts.stream().reduce(Observation.EMPTY,Observation::plus);
            var endpoint=endpoints.getOrDefault(key,new Endpoint(end,0,0));
            earliest=Math.min(earliest,endpoint.first());
            boolean fresh=endpoint.last()>=recent && now-endpoint.last()<=analysis.freshness();
            var rating=policy.rate(parts);
            rows.put(host.id(),new HostPeriod(total,parts,endpoint.first(),
                PacketLossAnalysisService.status(host,total.metrics().rated(rating)),
                fresh,fresh && endpoint.valid()>=recent,rating));
        }
        var progress=history.progress();
        boolean current=state.enabled() && end==progress.completeThrough() && progress.cursor()>=progress.boundary();
        var load=new IndicatorLoadStatus(current?"COMPLETE":"CATCHING_UP",earliest,
            Math.min(end,progress.processedAt()==null?end:progress.processedAt()),earliest,progress.cursor(),progress.boundary());
        var series=graph ? series(hosts,minutes,intervals) : List.<Observation>of();
        var data=new PeriodData(start,intervals,rows,series);
        return new AvailabilityCalculation(FORMAT,state.version(),state.updated(),end,load,hosts,Map.of(minutes,data));
    }

    private static String filter(Set<Key> selected,List<Object> args) {
        selected.forEach(k->{ args.add(k.host()); args.add(k.target()); });
        return "(host_id,target) IN (VALUES "+String.join(",",Collections.nCopies(selected.size(),"(?,?)"))+")";
    }

    private List<Observation> series(List<Host> hosts,int minutes,List<AvailabilityPeriod.Interval> intervals) {
        var points=new Observation[intervals.size()];
        Arrays.fill(points,Observation.EMPTY);
        var index=new TreeMap<Long,Integer>();
        for (int i=0;i<intervals.size();i++) index.put(intervals.get(i).from(),i);
        var keys=new HashSet<Key>();
        for (var h:hosts) if (!h.acknowledgedIcmpProblem()) keys.add(new Key(h.id(),h.ip()));
        if (!keys.isEmpty()) {
            var args=new ArrayList<Object>();
            args.add(minutes);
            String sql="""
                SELECT SUM(healthy),SUM(degraded),SUM(lost),SUM(errors),SUM(latency_sum),
                    MAX(last_sample_at),SUM(valid_minutes)
                FROM ping_trend WHERE period_minutes=? AND
                """+filter(keys,args)+" GROUP BY bucket_at";
            db.query(sql,rs->{
                var point=new Observation(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4),
                    rs.getDouble(5),rs.getLong(6),rs.getLong(7));
                var slot=index.floorEntry(point.lastSampleAt());
                if (slot!=null) points[slot.getValue()]=points[slot.getValue()].plus(point);
            },args.toArray());
        }
        return List.of(points);
    }
}
