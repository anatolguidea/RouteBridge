package md.routebridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MoldovanAddressTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void normalizesKnownAliasesWhilePreservingHouseSuffix() {
        var components = json.createObjectNode().put("locality", " Кишинёв ").put("street", "бул.\u00a0Дечебал")
            .put("house_number", "23/1").put("district", " Chișinău ");

        var address = MoldovanAddress.from(components);
        assertEquals(new MoldovanAddress("Chișinău", "Chișinău", "Decebal", "23/1"), address);
        assertTrue(address.matchesHouse("23/1"));
        assertFalse(address.matchesHouse("23"));
        assertFalse(address.matchesHouse("23A"));
        assertEquals("бул.\u00a0Дечебал", components.path("street").textValue());
    }

    @Test void preservesUnknownNamesAndDoesNotApplyCitySpecificAliasesElsewhere() {
        var components = json.createObjectNode().put("locality", "Бельцы")
            .put("street", "ул. Пушкина").put("house_number", "23B");
        var address = MoldovanAddress.from(components);
        assertEquals("Bălți", address.locality());
        assertEquals("ул. Пушкина", address.street());
        assertTrue(address.matchesHouse("23b"));
        assertFalse(address.matchesHouse("23"));
    }
}
