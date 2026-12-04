package md.routebridge;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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

    private Roads roads(String url,String version) {
        return new Roads(null,null,url,version,"","","","","");
    }
}
