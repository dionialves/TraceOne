package br.com.scriptping.availability;

import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import static br.com.scriptping.availability.AvailabilityCalculation.Observation;
import static br.com.scriptping.availability.AvailabilitySettings.Values;

@Component
public class PacketLossPolicy {
    private final AvailabilitySettings settings;
    private Values initial;
    @Autowired
    public PacketLossPolicy(AvailabilitySettings settings) { this.settings = settings; }
    public PacketLossPolicy() { this(null); initial = AvailabilitySettings.seed(); }
    public Values at(long time) { return settings == null ? initial : settings.at(time); }
    public Values current() { return settings == null ? initial : settings.current(); }
    private void replace(String key,double value) {
        var map = new HashMap<>(initial.values());
        map.put(key,value);
        initial = new Values(map);
    }
    void setHourNormalMaxPercent(double value) { replace("normalLoss",value); }
    void setHourCriticalMinPercent(double value) { replace("criticalLoss",value); }
    void validate() { if (initial != null) AvailabilitySettings.validate(initial.values()); }
    public Double visiblePercentage(long losses,long attempts) {
        return attempts == 0 ? null : 100d * losses / attempts;
    }
    public PacketLossAnalysis.Quality windowQuality(long losses,long attempts) {
        return attempts == 0 ? PacketLossAnalysis.Quality.DADOS_INSUFICIENTES
            : PacketLossAnalysis.Quality.valueOf(at(System.currentTimeMillis()).loss(visiblePercentage(losses,attempts)));
    }

    // Minute-aligned policy boundaries ensure that a rollup crossing a change is
    // resolved from smaller buckets, including after raw samples are deleted.
    List<AvailabilityPeriod.Interval> split(List<AvailabilityPeriod.Interval> intervals) {
        if (settings == null || settings.state().history().size() == 1) return intervals;
        var history = settings.state().history();
        var result = new ArrayList<AvailabilityPeriod.Interval>();
        for (var interval : intervals) {
            long from = interval.from();
            for (long boundary : history.subMap(from,false,interval.to(),false).keySet()) {
                result.add(new AvailabilityPeriod.Interval(from,boundary,true));
                from = boundary;
            }
            result.add(from == interval.from() ? interval : new AvailabilityPeriod.Interval(from,interval.to(),true));
        }
        return result;
    }
    public record Rating(String latency,String loss,String availability,int versions) {}
    public static String worst(String a,String b) {
        var order = List.of("SEM_DADOS","NORMAL","ATENCAO","CRITICO");
        return order.indexOf(a) >= order.indexOf(b) ? a : b;
    }
    long version(long time) { return settings==null ? 0 : settings.state().at(time).start(); }
    Map<Long,Observation> segments(List<Observation> points) {
        var result = new HashMap<Long,Observation>();
        var history = settings == null ? null : settings.state().history();
        for (var point : points) {
            if (point.lastSampleAt() == null) continue;
            long version = history == null ? 0 : history.floorKey(point.lastSampleAt());
            result.merge(version,point,Observation::plus);
        }
        return result;
    }
    Rating rate(Map<Long,Observation> segments, Map<Long,DoubleSummaryStatistics> averages) {
        String latency="SEM_DADOS", loss="SEM_DADOS", availability="SEM_DADOS";
        int count=0;
        for (var entry : segments.entrySet()) {
            var metrics=entry.getValue().metrics();
            if (metrics.total()==0) continue;
            count++;
            var rule=at(entry.getKey());
            latency=worst(latency,rule.latency(metrics.latency()));
            loss=worst(loss,rule.loss(metrics.loss()));
            var average=averages.get(entry.getKey());
            availability=worst(availability,rule.availability(average==null ? metrics.operational() : average.getAverage()));
        }
        return new Rating(latency,loss,availability,count);
    }
    Rating rate(List<Observation> points) { return rate(segments(points),Map.of()); }
}
