package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;

record MoldovanAddress(String locality, String district, String street, String house) {
    private static final Map<String, String> LOCALITIES = Map.ofEntries(
        Map.entry("кишинев", "Chișinău"), Map.entry("кишинёв", "Chișinău"), Map.entry("chisinau", "Chișinău"),
        Map.entry("бельцы", "Bălți"), Map.entry("balti", "Bălți"),
        Map.entry("кагул", "Cahul"), Map.entry("оргеев", "Orhei"),
        Map.entry("сороки", "Soroca"), Map.entry("унгены", "Ungheni"));

    private static final Map<String, String> CHISINAU_STREETS = Map.of(
        "дечебал", "Decebal", "дачия", "Dacia", "пушкина", "Alexandr Pușkin",
        "stefan cel mare", "Ștefan cel Mare");

    static MoldovanAddress from(JsonNode components) {
        String locality = field(components, "locality");
        locality = LOCALITIES.getOrDefault(key(locality), locality);
        String street = field(components, "street");
        if (locality.equalsIgnoreCase("Chișinău")) {
            String alias = key(street).replaceFirst("^(?:strada|str\\.?|bulevardul|bd\\.?|ул\\.?|улица|бул\\.?|бульвар) +", "");
            street = CHISINAU_STREETS.getOrDefault(alias, street);
        }
        return new MoldovanAddress(locality, field(components, "district"), street,
            field(components, "house_number"));
    }

    boolean matchesHouse(String candidate) {
        return !house.isBlank() && key(house).equals(key(text(candidate)));
    }

    private static String field(JsonNode components, String name) {
        return text(components.path(name).textValue());
    }

    private static String text(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFC)
            .replaceAll("[\\p{Z}\\s]+", " ").strip().replace('ş', 'ș').replace('ţ', 'ț')
            .replace('Ş', 'Ș').replace('Ţ', 'Ț');
    }

    private static String key(String text) {
        return text.toLowerCase(Locale.ROOT);
    }
}
