package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

record MoldovanAddress(String locality, String district, String street, String house, LocalityType localityType, StreetType streetType) {
    enum LocalityType {
        UNSPECIFIED, MUNICIPALITY, TOWN, VILLAGE, COMMUNE;

        boolean accepts(String field) {
            return switch (this) {
                case UNSPECIFIED -> true;
                case MUNICIPALITY -> List.of("city", "town", "municipality").contains(field);
                case TOWN -> field.equals("town") || field.equals("city");
                case VILLAGE -> field.equals("village") || field.equals("hamlet");
                case COMMUNE -> field.equals("municipality") || field.equals("village");
            };
        }
    }

    enum LocalityMatch { CONFIRMED, UNSPECIFIED, CONFLICT }
    enum DistrictMatch { CONFIRMED, UNSPECIFIED, CONFLICT }
    enum StreetMatch { CONFIRMED, UNSPECIFIED, CONFLICT }
    enum StreetType { UNSPECIFIED, STREET, ALLEY, BOULEVARD, HIGHWAY }

    private static final Pattern LOCALITY_PREFIX = Pattern.compile("(?iu)^(mun\\.|municipiul|or\\.|orașul|sat\\.|s\\.|satul|com\\.|comuna) +");
    private static final Pattern DISTRICT_PREFIX = Pattern.compile("(?iu)^(r-nul|raionul|r-n\\.|rn\\.|р-н|район) +");
    private static final Pattern STREET_PREFIX = Pattern.compile("(?iu)^(strada|str\\.) +");
    private static final Pattern ROAD_TITLE = Pattern.compile(
        "^(strada|str\\.|stradela|str-la\\.?|bulevardul|bd\\.|bul\\.|soseaua|sos\\.|улица|ул\\.|переулок|пер\\.|бульвар|бул\\.) +");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    // Nominatim may report both a village and its namesake town in the hierarchy.
    private static final List<String> LOCALITY_FIELDS = List.of("hamlet", "village", "town", "city", "municipality");
    private static final List<String> DISTRICT_FIELDS = List.of("district", "state_district", "county");
    private static final List<String> ROAD_FIELDS = List.of("road", "pedestrian", "residential", "living_street", "footway", "path");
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
        var prefix = LOCALITY_PREFIX.matcher(locality);
        LocalityType type = LocalityType.UNSPECIFIED;
        if (prefix.find()) {
            type = switch (key(prefix.group(1))) {
                case "mun.", "municipiul" -> LocalityType.MUNICIPALITY;
                case "or.", "orașul" -> LocalityType.TOWN;
                case "sat.", "s.", "satul" -> LocalityType.VILLAGE;
                default -> LocalityType.COMMUNE;
            };
            locality = locality.substring(prefix.end());
        }
        locality = normalizeLocality(locality);
        String street = field(components, "street");
        StreetType streetType = streetName(street).type();
        if (locality.equalsIgnoreCase("Chișinău")) {
            String alias = key(street).replaceFirst("^(?:strada|str\\.?|bulevardul|bd\\.?|ул\\.?|улица|бул\\.?|бульвар) +", "");
            street = CHISINAU_STREETS.getOrDefault(alias, street);
        }
        return new MoldovanAddress(locality, DISTRICT_PREFIX.matcher(field(components, "district")).replaceFirst(""),
            STREET_PREFIX.matcher(street).replaceFirst(""), field(components, "house_number"), type, streetType);
    }

    boolean matchesHouse(String candidate) {
        return !house.isBlank() && key(house).equals(key(text(candidate)));
    }

    LocalityMatch matchLocality(JsonNode details) {
        boolean hasSmallerLocality = false;
        for (String field : LOCALITY_FIELDS) {
            String candidate = normalizeLocality(LOCALITY_PREFIX.matcher(text(details.path(field).textValue())).replaceFirst(""));
            if (candidate.isBlank()) continue;
            if (key(locality).equals(key(candidate))) {
                if (!localityType.accepts(field)) return LocalityMatch.CONFLICT;
                return hasSmallerLocality ? LocalityMatch.UNSPECIFIED : LocalityMatch.CONFIRMED;
            }
            hasSmallerLocality = true;
        }
        return LocalityMatch.UNSPECIFIED;
    }

    DistrictMatch matchDistrict(JsonNode details) {
        if (district.isBlank()) return DistrictMatch.UNSPECIFIED;
        String expected = districtName(district);
        for (String name : DISTRICT_FIELDS) {
            String reported = field(details, name);
            // Nominatim also uses district for subdivisions such as a city sector.
            if (reported.isBlank() || !name.equals("county") && !DISTRICT_PREFIX.matcher(reported).find()) continue;
            boolean matches = Arrays.stream(reported.split("/")).map(MoldovanAddress::districtName).anyMatch(expected::equals);
            return matches ? DistrictMatch.CONFIRMED : DistrictMatch.CONFLICT;
        }
        return DistrictMatch.UNSPECIFIED;
    }

    private static String districtName(String name) {
        return fold(normalizeLocality(DISTRICT_PREFIX.matcher(text(name)).replaceFirst("")));
    }

    StreetMatch matchStreet(JsonNode details) {
        String name = ROAD_FIELDS.stream().map(part -> field(details, part))
            .filter(value -> !value.isBlank()).findFirst().orElse("");
        if (name.isBlank()) return StreetMatch.UNSPECIFIED;
        var candidate = streetName(name);
        boolean compatible = streetType == StreetType.UNSPECIFIED || candidate.type() == StreetType.UNSPECIFIED
            || streetType == candidate.type();
        return compatible && streetName(street).name().equals(candidate.name()) ? StreetMatch.CONFIRMED : StreetMatch.CONFLICT;
    }

    private record StreetName(String name, StreetType type) {}

    private static StreetName streetName(String value) {
        String name = fold(value);
        var title = ROAD_TITLE.matcher(name);
        if (!title.find()) return new StreetName(name, StreetType.UNSPECIFIED);
        var type = switch (title.group(1)) {
            case "strada", "str.", "улица", "ул." -> StreetType.STREET;
            case "stradela", "str-la", "str-la.", "переулок", "пер." -> StreetType.ALLEY;
            case "bulevardul", "bd.", "bul.", "бульвар", "бул." -> StreetType.BOULEVARD;
            default -> StreetType.HIGHWAY;
        };
        return new StreetName(name.substring(title.end()), type);
    }

    private static String normalizeLocality(String locality) {
        return LOCALITIES.getOrDefault(key(locality), locality);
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

    private static String fold(String text) {
        return MARKS.matcher(Normalizer.normalize(key(text), Normalizer.Form.NFD)).replaceAll("");
    }
}
