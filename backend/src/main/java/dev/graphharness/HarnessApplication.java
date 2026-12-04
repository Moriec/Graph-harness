package dev.graphharness;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

@SpringBootApplication
public class HarnessApplication {
    public static void main(String[] args) {
        SpringApplication.run(HarnessApplication.class, args);
    }

    @EventListener
    void reportPort(ApplicationReadyEvent event) {
        int port = event.getApplicationContext().getEnvironment()
            .getRequiredProperty("local.server.port", Integer.class);
        System.out.println("HARNESS_READY " + port);
    }
}
