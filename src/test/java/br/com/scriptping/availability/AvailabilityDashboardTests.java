package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;

import br.com.scriptping.zabbix.ZabbixService;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AvailabilityDashboardTests extends MinuteTestSupport {
    @Test void queriesOnlyPublishedCache() {
        var cache=mock(AvailabilityQueryService.class);
        var result=new AvailabilityDashboard.Result(host.groups(), queries.viewAt(List.of(host),5,now));
        when(cache.query(5,"g")).thenReturn(result);
        var dashboard=new AvailabilityDashboard(cache);
        var controller=new AvailabilityDashboardController(dashboard);
        assertThat(controller.data(5,"g").getBody().view().hosts()).hasSize(1);
        verify(cache).query(5,"g");
        assertThatThrownBy(()->controller.data(31,"")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoMoreInteractions(cache);
    }
    @Test void paginationSearchAndSortKeepFullSelectionTotals() {
        var report=queries.viewAt(List.of(),5,now).report();
        var metrics=report.total();
        var rows=java.util.stream.IntStream.range(0,1000).mapToObj(i->new AvailabilityDashboard.Row(
            "id-"+i,String.format("Roteador %04d",i),metrics,"10.0.0."+i,List.of(),"SEM_DADOS",false,false)).toList();
        var dashboard=mock(AvailabilityDashboard.class);
        when(dashboard.query(5,"")).thenReturn(new AvailabilityDashboard.Result(List.of(),new AvailabilityDashboard.View(report,rows)));
        var controller=new AvailabilityDashboardController(dashboard);
        var first=controller.dashboard(5,"","","name","asc",1).getBody();
        assertThat(first.page().pages()).isEqualTo(50);
        assertThat(first.view().hosts()).hasSize(20);
        assertThat(first.view().report()).isSameAs(report);
        var desc=controller.dashboard(5,"","","name","desc",1).getBody();
        assertThat(desc.view().hosts().getFirst().id()).isEqualTo("id-999");
        var found=controller.dashboard(5,"","10.0.0.999","name","asc",99).getBody();
        assertThat(found.view().hosts()).hasSize(1);
        assertThat(found.page().number()).isEqualTo(1);
        assertThat(found.page().selectedTotal()).isEqualTo(1000);
        assertThat(found.collectionStatus()).isEqualTo("SEM_DADOS");
        assertThat(controller.data(5,"").getHeaders().getCacheControl()).isEqualTo("no-store");
    }
    @Test void historicalFullRowsBypassTableFiltersButKeepTotalsAndStandardPagination() {
        var report=queries.viewAt(List.of(),5,now).report();
        var rows=java.util.stream.IntStream.range(0,25).mapToObj(i->new AvailabilityDashboard.Row(
            "id-"+i,"Host "+i,report.total(),"127.0.0.1",List.of(),"SEM_DADOS",false,false)).toList();
        var view=new AvailabilityDashboard.View(report,rows);
        var dashboard=mock(AvailabilityDashboard.class);
        long from=end-300000;
        var result=new AvailabilityDashboard.Result(List.of(),view);
        when(dashboard.historical(5,"",from,end,null)).thenReturn(result);
        when(dashboard.query(5,"")).thenReturn(result);
        var controller=new AvailabilityDashboardController(dashboard);
        var full=controller.dashboard(5,"","missing","name","desc",1,from,end,null,false,"","","",true).getBody();
        assertThat(full.view().hosts()).containsExactlyElementsOf(rows);
        assertThat(full.page()).isEqualTo(new AvailabilityDashboardController.Page(1,2,25,25,20));
        assertThat(full.view().report()).isSameAs(report);
        var standard=controller.dashboard(5,"","","name","asc",1,null,null,null,false,"","","",true).getBody();
        assertThat(standard.view().hosts()).hasSize(20);
        var filtered=controller.dashboard(5,"","missing","name","asc",1,from,end,null).getBody();
        assertThat(filtered.view().hosts()).isEmpty();
    }

    @Test void historicalRangeClipsEdgesAndUpdatesHostMetrics() {
        long from = end - 12 * 60_000;
        long to = end - 60_000;
        insert(from - 1, 4.0, null);
        insert(from + 1, 10.0, null);
        insert(from + 2, 30.0, null);
        insert(from + 3, null, "Tempo esgotado");
        insert(to, 4.0, null);
        drain(50);
        var view = queries.historical(List.of(host), from, to, new AvailabilityPeriod(11, "", 5, 0));
        var report = view.report();
        assertThat(report.from()).isEqualTo(from);
        assertThat(report.to()).isEqualTo(to);
        assertThat(report.total().total()).isEqualTo(3);
        assertThat(report.total().latency()).isEqualTo(20);
        assertThat(report.series().getFirst().partial()).isTrue();
        assertThat(report.series().getLast().metrics().technical()).isNull();
        assertThat(report.observedMillis()).isEqualTo(60_000);
        var dashboard = mock(AvailabilityDashboard.class);
        when(dashboard.historical(5, "g", from, to, 5))
            .thenReturn(new AvailabilityDashboard.Result(host.groups(), view));
        var response = new AvailabilityDashboardController(dashboard)
            .dashboard(5, "g", host.name(), "name", "asc", 1, from, to, 5).getBody();
        assertThat(response.view().hosts()).singleElement().satisfies(row -> {
            assertThat(row.id()).isEqualTo(host.id());
            assertThat(row.groups()).isEqualTo(host.groups());
            assertThat(row.metrics()).isEqualTo(report.total());
        });
    }
}
