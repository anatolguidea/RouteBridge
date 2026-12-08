package md.routebridge;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

@Component
final class RoutingAreas {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final GeometryFactory GEOMETRY = new GeometryFactory();

    private record Area(PreparedGeometry shape, String digest) {}

    private final Area service;
    private final Area excluded;
    private final String versionSuffix;

    RoutingAreas(ObjectMapper json, @Value("${RB_SERVICE_AREA_GEOJSON:}") String serviceJson,
                 @Value("${RB_SERVICE_AREA_GEOJSON_FILE:}") String serviceFile,
                 @Value("${RB_EXCLUDED_GEOJSON:}") String excludedJson,
                 @Value("${RB_EXCLUDED_GEOJSON_FILE:}") String excludedFile,
                 @Value("${RB_REQUIRE_SERVICE_AREA:false}") boolean requireServiceArea) {
        service = load(json, "RB_SERVICE_AREA_GEOJSON", serviceJson, serviceFile);
        excluded = load(json, "RB_EXCLUDED_GEOJSON", excludedJson, excludedFile);
        if (requireServiceArea && service == null)
            throw new IllegalArgumentException("Set RB_SERVICE_AREA_GEOJSON or RB_SERVICE_AREA_GEOJSON_FILE for release routing");
        versionSuffix = configured() ? "|prepared-areas-v1|" + Db.sha(digest(service) + "|" + digest(excluded)) : "||";
    }

    boolean configured() { return service != null || excluded != null; }
    String versionSuffix() { return versionSuffix; }

    boolean outside(Geometry geometry) { return service != null && !service.shape().covers(geometry); }
    boolean intersectsExclusion(Geometry geometry) { return excluded != null && excluded.shape().intersects(geometry); }

    static Geometry point(Roads.Point point) {
        return GEOMETRY.createPoint(new Coordinate(point.lon(), point.lat()));
    }

    static Geometry roadLine(JsonNode geoJson) {
        try {
            if (!"LineString".equals(geoJson.path("type").asText())) throw new IllegalArgumentException();
            var coordinates = geoJson.path("coordinates");
            if (coordinates.size() < 2) throw new IllegalArgumentException();
            return GEOMETRY.createLineString(positions(coordinates));
        } catch (IllegalArgumentException invalid) {
            throw Problem.unavailable("INVALID_OSRM_GEOMETRY");
        }
    }

    private static String digest(Area area) { return area == null ? "" : area.digest(); }

    private static Area load(ObjectMapper json, String variable, String inline, String file) {
        if (inline.isBlank() && file.isBlank()) return null;
        if (!inline.isBlank() && !file.isBlank())
            throw new IllegalArgumentException("Set only one of " + variable + " or " + variable + "_FILE");
        try {
            String source = file.isBlank() ? inline : readFile(Path.of(file));
            if (source.isBlank() || source.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
                throw new IllegalArgumentException();
            JsonNode geometry = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(source);
            if (!geometry.isObject() || geometry.has("crs")) throw new IllegalArgumentException();
            if ("FeatureCollection".equals(geometry.path("type").asText())) {
                var features = geometry.path("features");
                if (!features.isArray() || features.size() != 1 || !"Feature".equals(features.get(0).path("type").asText()))
                    throw new IllegalArgumentException();
                geometry = features.get(0);
            }
            if (geometry.has("crs")) throw new IllegalArgumentException();
            if ("Feature".equals(geometry.path("type").asText())) geometry = geometry.path("geometry");
            if (geometry.has("crs")) throw new IllegalArgumentException();
            var coordinates = geometry.path("coordinates");
            Geometry shape = switch (geometry.path("type").asText()) {
                case "Polygon" -> polygon(coordinates);
                case "MultiPolygon" -> multiPolygon(coordinates);
                default -> throw new IllegalArgumentException();
            };
            if (shape.isEmpty() || !shape.isValid()) throw new IllegalArgumentException();
            return new Area(PreparedGeometryFactory.prepare(shape), Db.sha(geometry.toString()));
        } catch (IOException | IllegalArgumentException invalid) {
            throw new IllegalArgumentException(variable + " requires valid WGS 84 Polygon or MultiPolygon GeoJSON up to 4 MiB");
        }
    }

    private static String readFile(Path path) throws IOException {
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException();
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException();
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static Polygon polygon(JsonNode rings) {
        if (!rings.isArray() || rings.isEmpty()) throw new IllegalArgumentException();
        LinearRing shell = ring(rings.get(0));
        var holes = new LinearRing[rings.size() - 1];
        for (int i = 1; i < rings.size(); i++) holes[i - 1] = ring(rings.get(i));
        return GEOMETRY.createPolygon(shell, holes);
    }

    private static LinearRing ring(JsonNode coordinates) {
        if (coordinates.size() < 4) throw new IllegalArgumentException();
        return GEOMETRY.createLinearRing(positions(coordinates));
    }

    private static Geometry multiPolygon(JsonNode items) {
        if (!items.isArray()) throw new IllegalArgumentException();
        var polygons = new Polygon[items.size()];
        for (int i = 0; i < items.size(); i++) polygons[i] = polygon(items.get(i));
        return GEOMETRY.createMultiPolygon(polygons);
    }

    private static Coordinate[] positions(JsonNode values) {
        if (!values.isArray()) throw new IllegalArgumentException();
        var points = new Coordinate[values.size()];
        for (int i = 0; i < values.size(); i++) {
            JsonNode pair = values.get(i);
            if (!pair.isArray() || pair.size() != 2 || !pair.get(0).isNumber() || !pair.get(1).isNumber())
                throw new IllegalArgumentException();
            double lon = pair.get(0).asDouble();
            double lat = pair.get(1).asDouble();
            if (!(Math.abs(lon) <= 180 && Math.abs(lat) <= 90)) throw new IllegalArgumentException();
            points[i] = new Coordinate(lon, lat);
        }
        return points;
    }
}
