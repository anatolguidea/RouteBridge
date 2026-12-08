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
        assertEquals(new MoldovanAddress("Chișinău", "Chișinău", "Decebal", "23/1",
            MoldovanAddress.LocalityType.UNSPECIFIED, MoldovanAddress.StreetType.BOULEVARD), address);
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

    @Test void normalizesRegistryPrefixesAndKeepsLocalityTypeToDisambiguateNamesakes() {
        var components = json.createObjectNode().put("locality", "or. Cornești").put("district", "r-nul Ungheni")
            .put("street", "str. Ștefan cel Mare").put("house_number", "23/1");
        var town = MoldovanAddress.from(components);
        assertEquals("Cornești", town.locality());
        assertEquals("Ungheni", town.district());
        assertEquals("Ștefan cel Mare", town.street());
        assertEquals("23/1", town.house());
        var townResult = json.createObjectNode().put("town", "Cornești");
        var villageResult = json.createObjectNode().put("town", "Cornești").put("village", "Cornești");
        assertEquals(MoldovanAddress.LocalityMatch.CONFIRMED, town.matchLocality(townResult));
        assertEquals(MoldovanAddress.LocalityMatch.CONFLICT, town.matchLocality(villageResult));
        var village = MoldovanAddress.from(components.put("locality", "sat. Cornești").put("street", "str-la Ștefan cel Mare"));
        assertEquals("str-la Ștefan cel Mare", village.street());
        assertEquals(MoldovanAddress.LocalityMatch.CONFIRMED, village.matchLocality(villageResult));
        assertEquals(MoldovanAddress.LocalityMatch.CONFLICT, village.matchLocality(townResult));
        assertEquals(MoldovanAddress.LocalityMatch.UNSPECIFIED, village.matchLocality(json.createObjectNode()));
    }

    @Test void distinguishesTheRequestedSettlementFromItsAdministrativeParent() {
        var town = MoldovanAddress.from(json.createObjectNode().put("locality", "or. Stăuceni"));
        var throughVillage = json.createObjectNode().put("village", "Goianul Nou").put("town", "Stăuceni");
        var inTown = json.createObjectNode().put("suburb", "Centru").put("town", "Stăuceni");
        assertEquals(MoldovanAddress.LocalityMatch.UNSPECIFIED, town.matchLocality(throughVillage));
        assertEquals(MoldovanAddress.LocalityMatch.CONFIRMED, town.matchLocality(inTown));
    }

    @Test void comparesDistrictsWithoutTreatingCitySectorsAsDistricts() {
        var address = MoldovanAddress.from(json.createObjectNode().put("district", "r-nul Rezina"));
        assertEquals(MoldovanAddress.DistrictMatch.CONFIRMED,
            address.matchDistrict(json.createObjectNode().put("district", "Raionul Rezina / Rezina District")));
        assertEquals(MoldovanAddress.DistrictMatch.CONFLICT,
            address.matchDistrict(json.createObjectNode().put("district", "Raionul Orhei")));
        assertEquals(MoldovanAddress.DistrictMatch.UNSPECIFIED,
            address.matchDistrict(json.createObjectNode().put("district", "Centru").put("state_district", "Nord")));
        assertEquals(MoldovanAddress.DistrictMatch.CONFIRMED,
            address.matchDistrict(json.createObjectNode().put("district", "Centru").put("county", "Rezina")));
        var ungheni = MoldovanAddress.from(json.createObjectNode().put("district", "р-н Унгены"));
        assertEquals(MoldovanAddress.DistrictMatch.CONFIRMED,
            ungheni.matchDistrict(json.createObjectNode().put("state_district", "raionul Ungheni")));
        var riscani = MoldovanAddress.from(json.createObjectNode().put("district", "Riscani"));
        assertEquals(MoldovanAddress.DistrictMatch.CONFIRMED,
            riscani.matchDistrict(json.createObjectNode().put("district", "Raionul Rîșcani")));
    }

    @Test void normalizesStreetSpellingAndSeparatesStreetsFromAlleys() {
        var address = MoldovanAddress.from(json.createObjectNode().put("street", "str. Ștefan cel Mare"));
        assertEquals(MoldovanAddress.StreetMatch.CONFIRMED,
            address.matchStreet(json.createObjectNode().put("road", "Strada Stefan cel Mare")));
        assertEquals(MoldovanAddress.StreetMatch.CONFLICT,
            address.matchStreet(json.createObjectNode().put("road", "Stradela Ștefan cel Mare")));
        assertEquals(MoldovanAddress.StreetMatch.UNSPECIFIED, address.matchStreet(json.createObjectNode()));
        var russian = MoldovanAddress.from(json.createObjectNode().put("street", "пер. Садовый"));
        assertEquals(MoldovanAddress.StreetMatch.CONFIRMED,
            russian.matchStreet(json.createObjectNode().put("road", "переулок Садовый")));
        assertEquals(MoldovanAddress.StreetMatch.CONFLICT,
            russian.matchStreet(json.createObjectNode().put("road", "переулок Новый")));
    }
}
