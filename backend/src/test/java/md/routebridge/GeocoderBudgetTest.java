package md.routebridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

final class GeocoderBudgetTest {
    private final Db db=mock(Db.class);
    private final TechnicalBudget budget=mock(TechnicalBudget.class);
    private final Roads roads=new Roads(db,budget,"","unconfigured","","","https://geocoder.invalid","","");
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
        var publicService=new Roads(db,budget,"","unconfigured","","","https://nominatim.openstreetmap.org.","","");
        var address=json.createObjectNode().put("street","Stradă sintetică").put("locality","Chișinău");
        assertEquals("GEOCODER_NOT_ALLOWED",
            assertThrows(Problem.class,()->publicService.candidates(tenant,address)).getMessage());
        verifyNoInteractions(db,budget);
    }
}
