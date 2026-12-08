package md.routebridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class RoadsTest {
    @Test void configuredNetworkAppliesToDemoAndOperationalPlans() {
        var roads=roads("http://127.0.0.1:5000","local-map-1");

        assertEquals("local-map-1",roads.activeVersion(true));
        assertEquals("local-map-1",roads.activeVersion(false));
    }

    @Test void syntheticNetworkRequiresDemoAndNoOsrmConfiguration() {
        var disabled=roads("","unconfigured");

        assertEquals(Roads.DEMO_MATRIX_VERSION,disabled.activeVersion(true));
        assertNull(disabled.activeVersion(false));
        assertNull(roads("http://127.0.0.1:5000","unconfigured").activeVersion(true));
        assertNull(roads("","local-map-1").activeVersion(true));
        assertNull(roads("http://127.0.0.1:5000",Roads.DEMO_MATRIX_VERSION).activeVersion(true));
    }

    @Test void mixedPlanVersionDependsOnEachUsedGraphAndSurvivesReordering() throws Exception {
        var roads=roads("http://127.0.0.1:5000","local-map-1");
        var mapper=new ObjectMapper();
        var mixed=mapper.readTree("""
            {"vehicles":[{"routing_profile":"truck"},{}]}
            """);
        var reverse=mapper.readTree("""
            {"vehicles":[{},{"routing_profile":"truck"}]}
            """);
        var legacy=mapper.readTree("""
            {"vehicles":[{}]}
            """);
        assertNull(roads.planVersion(mixed));
        roads.vehicleProfiles("""
            {"truck":{"url":"http://127.0.0.1:5001","version":"truck-v1","profile":"truck"}}
            """);
        String version=roads.planVersion(mixed);
        assertTrue(version.startsWith("fleet-"));
        assertEquals(version,roads.planVersion(reverse));
        assertEquals("local-map-1",roads.planVersion(legacy));
        roads.vehicleProfiles("""
            {"truck":{"url":"http://127.0.0.1:5001","version":"truck-v2","profile":"truck"}}
            """);
        assertNotEquals(version,roads.planVersion(mixed));
        assertThrows(IllegalArgumentException.class,()->roads.vehicleProfiles("""
            {"truck":{"url":"http://127.0.0.1:5000","version":"wrong-graph","profile":"truck"}}
            """));
    }

    @Test void recognizesOnlyTheSolversExplicitBusyResponse() throws Exception {
        var body=new AtomicReference<>("{\"code\":\"OPTIMIZER_BUSY\"}");
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/solve",exchange->{
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] reply=body.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(503,reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        try {
            var json=new ObjectMapper();
            var roads=new Roads(new Db(json,null,null),null,"","unconfigured",
                "http://127.0.0.1:"+server.getAddress().getPort(),"local-solver-fixture","",new RoutingAreas(json,"","","","",false));
            var request=json.createObjectNode().put("search_budget_seconds",1);
            var busy=assertThrows(Problem.class,()->roads.solve(request));
            assertEquals("OPTIMIZER_BUSY",busy.getMessage());
            assertEquals(503,busy.status);
            body.set("{\"code\":\"MAINTENANCE\"}");
            assertEquals("OPTIMIZER_UNAVAILABLE",assertThrows(Problem.class,()->roads.solve(request)).getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test void optimizerProbeDetectsServiceFailureAndRecovery() throws Exception {
        var status=new AtomicInteger(200);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/health",exchange->{
            try (exchange) {
                assertEquals("GET",exchange.getRequestMethod());
                assertNull(exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.sendResponseHeaders(status.get(),-1);
            }
        });
        server.start();
        var json=new ObjectMapper();
        var roads=new Roads(new Db(json,null,null),null,"","unconfigured",
            "http://127.0.0.1:"+server.getAddress().getPort(),"local-solver-fixture","",new RoutingAreas(json,"","","","",false));
        try {
            assertTrue(roads.optimizerReachable().get(4,TimeUnit.SECONDS));
            status.set(503);
            assertFalse(roads.optimizerReachable().get(4,TimeUnit.SECONDS));
            status.set(200);
            assertTrue(roads.optimizerReachable().get(4,TimeUnit.SECONDS));
        } finally {
            server.stop(0);
        }
        assertFalse(roads.optimizerReachable().get(4,TimeUnit.SECONDS));
    }

    private Roads roads(String url,String version) {
        var json=new ObjectMapper();
        return new Roads(new Db(json,null,null),null,url,version,"","","",new RoutingAreas(json,"","","","",false));
    }
}
