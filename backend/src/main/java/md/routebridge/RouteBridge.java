package md.routebridge;

import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class RouteBridge {
    public static void main(String[] args) {
        if (args.length==1 && "migrate".equals(args[0])) {
            Flyway.configure().dataSource(required("RB_DB_URL"),required("RB_MIGRATION_USER"),
                required("RB_MIGRATION_PASSWORD")).load().migrate();
            return;
        }
        SpringApplication.run(RouteBridge.class, args);
    }

    private static String required(String name) {
        String value=System.getenv(name);
        if (value==null || value.isBlank()) throw new IllegalStateException("Missing configuration: "+name);
        return value;
    }
}
