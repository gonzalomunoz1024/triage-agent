package com.triage.agent.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Desktop mode: once the server is up, open the UI in the default browser so starting the app
 * "just opens Triage Agent".
 */
@Slf4j
@Component
@Profile("desktop")
public class BrowserLauncher implements ApplicationListener<ApplicationReadyEvent> {

    private final String url;

    public BrowserLauncher(@Value("${server.port:8790}") int port) {
        this.url = "http://localhost:" + port;
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        try {
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("mac")) {
                Runtime.getRuntime().exec(new String[] { "open", url });
            } else if (os.contains("win")) {
                Runtime.getRuntime().exec(new String[] { "rundll32", "url.dll,FileProtocolHandler", url });
            } else {
                Runtime.getRuntime().exec(new String[] { "xdg-open", url });
            }
            log.info("desktop mode: opened {}", url);
        } catch (Exception e) {
            log.warn("desktop mode: could not open browser; visit {} manually", url, e);
        }
    }
}
