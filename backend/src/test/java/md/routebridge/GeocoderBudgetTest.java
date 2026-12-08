package md.routebridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

final class GeocoderBudgetTest {
    private final Db db=mock(Db.class);
    private final TechnicalBudget budget=mock(TechnicalBudget.class);
    private final RoutingAreas areas=new RoutingAreas(db.json,"","","","",false);
    private final Roads roads=new Roads(db,budget,"","unconfigured","","","https://geocoder.invalid",areas);
    private final UUID tenant=UUID.randomUUID();
    private final ObjectMapper json=new ObjectMapper();

    @Test void cachedAddressWorksWithoutConsumingProviderBudget() {
        var address=json.createObjectNode().put("street","Strada de test").put("locality","Chișinău");
        var expected=json.createArrayNode();
        expected.addObject().put("label","Adresă de test");
        when(db.optional(anyString(),eq(tenant),anyString())).thenReturn(Optional.of(Map.of("candidates","cached")));
        when(db.read("cached")).thenReturn(expected);

        assertSame(expected,roads.candidates(tenant,address));
        verifyNoInteractions(budget);
    }

    @Test void uncachedAddressChecksBudgetBeforeCallingProvider() {
        var address=json.createObjectNode().put("street","Strada fără cache").put("locality","Chișinău");
        var denied=new Problem(429,"TECHNICAL_LIMIT_REACHED",Map.of());
        when(db.optional(anyString(),eq(tenant),anyString())).thenReturn(Optional.empty());
        doThrow(denied).when(budget).consume(tenant,TechnicalBudget.Resource.GEOCODER_REQUESTS,1);

        assertSame(denied,assertThrows(Problem.class,()->roads.candidates(tenant,address)));
        verify(budget).consume(tenant,TechnicalBudget.Resource.GEOCODER_REQUESTS,1);
    }

    @Test void rejectsThePublicNominatimServiceBeforeUsingCacheOrBudget() {
        var publicService=new Roads(db,budget,"","unconfigured","","","https://nominatim.openstreetmap.org.",areas);
        var address=json.createObjectNode().put("street","Stradă sintetică").put("locality","Chișinău");
        assertEquals("GEOCODER_NOT_ALLOWED",
            assertThrows(Problem.class,()->publicService.candidates(tenant,address)).getMessage());
        roads.geocoderFallback("https://nominatim.openstreetmap.org.");
        assertEquals("GEOCODER_NOT_ALLOWED",assertThrows(Problem.class,()->roads.candidates(tenant,address)).getMessage());
        verifyNoInteractions(db,budget);
    }

    @Test void mergesFallbackCandidatesAndSkipsItWhenThePrimaryFindsTheAddress() throws Exception {
        try (var providers=new Geocoders()) {
            providers.primary.set(new Reply(200,candidate("Primary review","4")));
            providers.secondary.set(new Reply(200,candidate("Secondary match","3")));
            var candidates=providers.roads.candidates(tenant,exampleAddress());
            assertEquals(1,candidates.size());
            assertEquals("Secondary match",candidates.path(0).path("label").asText());
            assertEquals("house_number_match",candidates.path(0).path("precision").asText());

            providers.primary.set(new Reply(200,candidate("Primary match","3")));
            assertEquals("Primary match",providers.roads.candidates(tenant,exampleAddress()).path(0).path("label").asText());
            assertEquals(1,providers.secondaryCalls.get());
            verify(budget,times(3)).consume(tenant,TechnicalBudget.Resource.GEOCODER_REQUESTS,1);
            verify(providers.database,times(2)).run(anyString(),eq(tenant),anyString(),anyString());
        }
    }

    @Test void keepsFallbackAndPrimaryResultsAvailableDuringEitherProviderOutageWithoutCachingThem() throws Exception {
        try (var providers=new Geocoders()) {
            providers.primary.set(new Reply(503,"{}"));
            providers.secondary.set(new Reply(200,candidate("Secondary match","3")));
            assertEquals("Secondary match",providers.roads.candidates(tenant,exampleAddress()).path(0).path("label").asText());

            providers.secondary.set(new Reply(200,"[]"));
            assertEquals("GEOCODER_UNAVAILABLE",
                assertThrows(Problem.class,()->providers.roads.candidates(tenant,exampleAddress())).getMessage());

            providers.primary.set(new Reply(200,candidate("Primary review","4")));
            providers.secondary.set(new Reply(200,"{}"));
            var review=providers.roads.candidates(tenant,exampleAddress()).path(0);
            assertEquals("Primary review",review.path("label").asText());
            assertEquals("review_required",review.path("precision").asText());
            assertEquals(3,providers.secondaryCalls.get());
            verify(providers.database,never()).run(anyString(),eq(tenant),anyString(),anyString());
        }
    }

    @Test void chargesTheFallbackToTheSameBudgetAndReturnsExistingSuggestionsIfTheQuotaIsReached() throws Exception {
        try (var providers=new Geocoders()) {
            var limit=new Problem(429,"TECHNICAL_LIMIT_REACHED",Map.of("retry_after",30));
            doNothing().doThrow(limit).when(budget).consume(tenant,TechnicalBudget.Resource.GEOCODER_REQUESTS,1);
            providers.primary.set(new Reply(200,candidate("Primary review","4")));
            assertEquals("Primary review",providers.roads.candidates(tenant,exampleAddress()).path(0).path("label").asText());
            assertEquals(0,providers.secondaryCalls.get());
            verify(budget,times(2)).consume(tenant,TechnicalBudget.Resource.GEOCODER_REQUESTS,1);
            verify(providers.database,never()).run(anyString(),eq(tenant),anyString(),anyString());
        }
    }

    private ObjectNode exampleAddress() {
        return json.createObjectNode().put("locality","or. Stăuceni").put("district","Chișinău")
            .put("street","str. Exemplu").put("house_number","3");
    }

    private String candidate(String label,String house) {
        var candidates=json.createArrayNode();
        candidates.addObject().put("lat","47.12").put("lon","28.85").put("display_name",label)
            .putObject("address").put("town","Stăuceni").put("county","Chișinău")
            .put("road","Strada Exemplu").put("house_number",house).put("country_code","md");
        return candidates.toString();
    }

    private record Reply(int status,String body) {}

    private final class Geocoders implements AutoCloseable {
        final HttpServer server;
        final Db database=spy(new Db(json,null,null));
        final AtomicReference<Reply> primary=new AtomicReference<>(new Reply(200,"[]"));
        final AtomicReference<Reply> secondary=new AtomicReference<>(new Reply(200,"[]"));
        final AtomicInteger secondaryCalls=new AtomicInteger();
        final Roads roads;

        Geocoders() throws Exception {
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/primary/search",exchange->respond(exchange,primary.get()));
            server.createContext("/secondary/search",exchange->{
                secondaryCalls.incrementAndGet();
                respond(exchange,secondary.get());
            });
            doReturn(Optional.empty()).when(database).optional(anyString(),eq(tenant),anyString());
            doReturn(1).when(database).run(anyString(),eq(tenant),anyString(),anyString());
            String base="http://127.0.0.1:"+server.getAddress().getPort();
            roads=new Roads(database,budget,"","unconfigured","","",base+"/primary",new RoutingAreas(json,"","","","",false));
            roads.geocoderFallback(base+"/secondary");
            server.start();
        }

        @Override public void close() { server.stop(0); }
    }

    private static void respond(HttpExchange exchange,Reply reply) throws IOException {
        try (exchange) {
            byte[] bytes=reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(),bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Test void ordersMatchingStreetAndSettlementBeforeNamesakesAndFlagsDifferences() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/search",exchange->{
            try (exchange) {
                byte[] reply="""
                    [
                      {"lat":"47.14","lon":"28.85","display_name":"Alt raion","address":{"town":"Stăuceni",
                        "road":"Strada Exemplu","house_number":"3","district":"Raionul Orhei","country_code":"md"}},
                      {"lat":"47.10","lon":"28.85","display_name":"Alt sat","address":{"village":"Goianul Nou",
                        "town":"Stăuceni","road":"Strada Exemplu","house_number":"3","country_code":"md"}},
                      {"lat":"47.11","lon":"28.85","display_name":"Stradela","address":{"town":"Stăuceni",
                        "road":"Stradela Exemplu","house_number":"3","country_code":"md"}},
                      {"lat":"47.13","lon":"28.85","display_name":"Adresă fără raion","address":{"town":"Stăuceni",
                        "road":"Strada Exemplu","house_number":"3","country_code":"md"}},
                      {"lat":"47.12","lon":"28.85","display_name":"Strada","address":{"town":"Stăuceni",
                        "road":"Strada Exemplu","house_number":"3","county":"Chisinau","country_code":"md"}}
                    ]
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        try {
            var database=spy(new Db(json,null,null));
            doReturn(Optional.empty()).when(database).optional(anyString(),eq(tenant),anyString());
            doReturn(1).when(database).run(anyString(),eq(tenant),anyString(),anyString());
            var localRoads=new Roads(database,budget,"","unconfigured","","",
                "http://127.0.0.1:"+server.getAddress().getPort(),new RoutingAreas(json,"","","","",false));
            var address=json.createObjectNode().put("locality","or. Stăuceni").put("district","Chișinău")
                .put("street","str. Exemplu").put("house_number","3");

            var candidates=localRoads.candidates(tenant,address);
            assertEquals("Strada",candidates.path(0).path("label").asText());
            assertEquals("house_number_match",candidates.path(0).path("precision").asText());
            assertEquals("Adresă fără raion",candidates.path(1).path("label").asText());
            assertEquals("house_number_match",candidates.path(1).path("precision").asText());
            assertEquals("review_required",candidates.path(2).path("precision").asText());
            assertEquals("review_required",candidates.path(3).path("precision").asText());
            assertEquals("Alt raion",candidates.path(4).path("label").asText());
            assertEquals("review_required",candidates.path(4).path("precision").asText());
            verify(budget).consume(tenant,TechnicalBudget.Resource.GEOCODER_REQUESTS,1);
        } finally {
            server.stop(0);
        }
    }
}
