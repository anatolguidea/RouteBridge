package md.routebridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

final class RoutingAreasTest {
    private static final String AREA = """
        {"type":"Polygon","coordinates":[[[28.8,47.0],[28.9,47.0],[28.9,47.1],[28.8,47.1],[28.8,47.0]]]}
        """;
    private static final String EXCLUDED = """
        {"type":"Polygon","coordinates":[[[28.84,47.03],[28.85,47.03],[28.85,47.04],[28.84,47.04],[28.84,47.03]]]}
        """;
    private final ObjectMapper json = new ObjectMapper();

    @Test void loadsAReadOnlyShapeAndRejectsBothFormsConfiguredAtOnce(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("coverage.geojson");
        Files.writeString(file, "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"geometry\":" + AREA + "}]}");
        var fromFile = new RoutingAreas(json, "", file.toString(), EXCLUDED, "", true);
        var fromText = new RoutingAreas(json, AREA, "", EXCLUDED, "", true);
        assertEquals(fromText.versionSuffix(), fromFile.versionSuffix());
        assertThrows(IllegalArgumentException.class, () -> new RoutingAreas(json, AREA, file.toString(), "", "", true));
        assertThrows(IllegalArgumentException.class, () -> new RoutingAreas(json, "", directory.resolve("missing.geojson").toString(), "", "", true));
    }

    @Test void releaseRejectsMissingOrInvalidArea() {
        assertThrows(IllegalArgumentException.class, () -> new RoutingAreas(json, "", "", "", "", true));
        var crossed = """
            {"type":"Polygon","coordinates":[[[28.8,47],[28.9,47.1],[28.9,47],[28.8,47.1],[28.8,47]]]}
            """;
        assertThrows(IllegalArgumentException.class, () -> new RoutingAreas(json, crossed, "", "", "", false));
        assertThrows(IllegalArgumentException.class, () -> new RoutingAreas(json, AREA + "{}", "", "", "", false));
        assertFalse(new RoutingAreas(json, "", "", "", "", false).configured());
    }

    @Test void checksTheEntireRouteAndTreatsExclusionBoundariesAsExcluded() throws Exception {
        var areas = new RoutingAreas(json, AREA, "", EXCLUDED, "", true);
        assertFalse(areas.outside(RoutingAreas.point(new Roads.Point(47.03, 28.8))));
        assertTrue(areas.outside(RoutingAreas.point(new Roads.Point(47.03, 28.79))));
        assertTrue(areas.outside(RoutingAreas.roadLine(json.readTree("""
            {"type":"LineString","coordinates":[[28.83,47.02],[28.79,47.05],[28.83,47.09]]}
            """))));
        assertTrue(areas.intersectsExclusion(RoutingAreas.roadLine(json.readTree("""
            {"type":"LineString","coordinates":[[28.83,47.03],[28.86,47.03]]}
            """))));
        assertFalse(areas.intersectsExclusion(RoutingAreas.roadLine(json.readTree("""
            {"type":"LineString","coordinates":[[28.83,47.02],[28.86,47.02]]}
            """))));
    }
}
