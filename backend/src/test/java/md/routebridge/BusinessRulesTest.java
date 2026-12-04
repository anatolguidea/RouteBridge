package md.routebridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.*;

import static org.junit.jupiter.api.Assertions.*;

class BusinessRulesTest {
    @Test void chisinauClockChangesRejectNonUniqueLocalTimes() {
        ZoneId zone=ZoneId.of("Europe/Chisinau");
        LocalDate day=LocalDate.of(2026,3,29);
        LocalTime gap=IntStreamTimes.firstNonUnique(day,zone);
        assertEquals("AMBIGUOUS_OR_MISSING_LOCAL_TIME",assertThrows(Problem.class,()->Problem.at(day,gap,zone)).getMessage());
        assertEquals(Instant.parse("2026-12-03T07:00:00Z"),Problem.at(LocalDate.of(2026,12,3),LocalTime.of(9,0),zone));
    }

    @Test void routeRejectsLongitudeLatitudeInversion() {
        var point=new Roads.Point(47.02,28.85);
        assertEquals("28.85,47.02",point.osrm());
        assertThrows(Problem.class,()->new Roads.Point(28.85,47.02));
    }

    @Test void privateAndSharedDestinationsAreDenied() throws Exception {
        for (String ip:new String[]{"127.0.0.1","10.0.0.4","100.65.1.4","169.254.169.254","192.168.2.1",
            "0.0.0.0","::1","::ffff:192.168.1.2","fd12::1","2001:db8::1","224.0.0.1"})
            assertFalse(CrmTransport.publicAddress(InetAddress.getByName(ip)), ip);
        assertTrue(CrmTransport.publicAddress(InetAddress.getByName("8.8.8.8")));
    }

    @Test void independentValidatorRejectsOmissionOrWrongRemainingCapacity() throws Exception {
        var json=new ObjectMapper();
        var problem=json.readTree("""
            {"input_hash":"t","matrix_version":"m","distances":[[0,10],[12,0]],"durations":[[0,10],[12,0]],
             "vehicles":[{"id":"v","start":0,"end":400,"loading_seconds":5,"break_start":50,"break_seconds":30,
              "capacity_grams":1000,"capacity_cm3":null,"cost_per_km_minor":2,"cost_per_min_minor":1,"fixed_cost_minor":0}],
             "stops":[{"id":"a","node":1,"earliest":20,"latest":30,"service_seconds":5,"required":true,
               "allowed":["v"],"grams":200,"volume_cm3":null}]}
            """);
        var solution=json.readTree("""
            {"input_hash":"t","matrix_version":"m","objective_scaled":1982,"unassigned":[],
             "routes":[{"vehicle":"v","start":0,"end":37,"stops":[{"id":"a","eta":20,"service_end":25}],
                "distance_meters":22,"duration_seconds":37,"cost_scaled":1982}]}
            """);
        assertDoesNotThrow(()->PlanValidator.verify(problem,solution));
        ((com.fasterxml.jackson.databind.node.ObjectNode) problem.path("vehicles").path(0)).put("capacity_grams",100);
        assertThrows(Problem.class,()->PlanValidator.verify(problem,solution));
        ((com.fasterxml.jackson.databind.node.ArrayNode) solution.path("routes")).removeAll();
        assertThrows(Problem.class,()->PlanValidator.verify(problem,solution));
    }

    private static final class IntStreamTimes {
        static LocalTime firstNonUnique(LocalDate day, ZoneId zone) {
            return java.util.stream.IntStream.range(0,24*60).mapToObj(n->LocalTime.of(n/60,n%60))
                .filter(time->zone.getRules().getValidOffsets(day.atTime(time)).size()!=1).findFirst().orElseThrow();
        }
    }
}
