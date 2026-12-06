package com.leads.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Safety (2026-12-06): application.yml still makes {@code windows-dev} the default profile, so a server started
 * without {@code SPRING_PROFILES_ACTIVE} runs as a development machine. The developer-only features (the login code in
 * the API response, the API docs) now need {@code APP_DEV_MACHINE=true} as well; without it this warning says which
 * profile is running and how to switch the server to {@code prod} (docs/runbooks/live-tomcat.md).
 */
@Slf4j
@Component
@Profile("windows-dev")
public class DevProfileWarning {

    private final boolean devMachine;

    public DevProfileWarning(@Value("${APP_DEV_MACHINE:false}") boolean devMachine) {
        this.devMachine = devMachine;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warn() {
        if (devMachine) {
            log.info("Profile windows-dev on a developer machine (APP_DEV_MACHINE=true): login codes in responses and API docs are on.");
            return;
        }
        log.warn("""

                ************************************************************************************************
                * This server runs the DEVELOPMENT profile 'windows-dev' (no SPRING_PROFILES_ACTIVE was set).  *
                * Developer-only features are OFF (no APP_DEV_MACHINE=true): login codes are not returned and   *
                * the API docs are hidden. If this is a real server, switch it to SPRING_PROFILES_ACTIVE=prod   *
                * with the prod environment variables: docs/runbooks/live-tomcat.md.                           *
                ************************************************************************************************""");
    }

    boolean devMachine() { return devMachine; }
}
