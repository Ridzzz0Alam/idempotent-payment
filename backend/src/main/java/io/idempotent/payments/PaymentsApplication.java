package io.idempotent.payments;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;

@SpringBootApplication
public class PaymentsApplication {

    private static final Logger log = LoggerFactory.getLogger(PaymentsApplication.class);

    @Value("${app.instance-id}")
    private String instance;

    public static void main(String[] args) {
        SpringApplication.run(PaymentsApplication.class, args);
    }

    @EventListener
    void onReady(WebServerInitializedEvent event) {
        log.info("{} listening on :{}", instance, event.getWebServer().getPort());
    }
}
