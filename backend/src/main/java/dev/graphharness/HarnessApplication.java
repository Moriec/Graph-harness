package dev.graphharness;

import java.io.IOException;
import java.util.Map;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

@SpringBootApplication
public class HarnessApplication {
    public static void main(String[] args) throws IOException {
        var app = new SpringApplication(HarnessApplication.class);
        var directory = System.getenv("HARNESS_DATA_DIR");
        if (directory == null || directory.isBlank()) {
            app.run(args);
            return;
        }

        // Acquire before creating the application context so no storage bean can open files first.
        var data = ServiceDataDirectory.acquire(directory);
        app.setDefaultProperties(Map.of("HARNESS_KERNEL_DB_FILE", data.resolve("kernel.sqlite").toString()));
        app.addInitializers(context -> {
            var beans = (DefaultListableBeanFactory) context.getBeanFactory();
            beans.registerSingleton("serviceDataDirectory", data);
            beans.registerDisposableBean("serviceDataDirectory", data::close);
        });
        try {
            app.run(args);
        } catch (RuntimeException | Error failure) {
            try {
                data.close();
            } catch (IOException error) {
                failure.addSuppressed(error);
            }
            throw failure;
        }
    }

    @EventListener
    void reportPort(ApplicationReadyEvent event) throws IOException {
        var context = event.getApplicationContext();
        int port = context.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        var data = context.getBeanProvider(ServiceDataDirectory.class).getIfAvailable();
        if (data != null) data.publishPort(port);
        System.out.println("HARNESS_READY " + port);
    }
}
