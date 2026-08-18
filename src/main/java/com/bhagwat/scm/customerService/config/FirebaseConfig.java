package com.bhagwat.scm.customerService.config;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;

@Configuration
@Slf4j
public class FirebaseConfig {

    @Value("${FIREBASE_SERVICE_ACCOUNT_JSON:}")
    private String serviceAccountJson;

    @PostConstruct
    public void initFirebase() throws IOException {
        if (!FirebaseApp.getApps().isEmpty()) return;

        InputStream credentialsStream;
        if (!serviceAccountJson.isBlank()) {
            // Production: env var (raw JSON or base64-encoded)
            byte[] bytes = serviceAccountJson.trim().startsWith("{")
                    ? serviceAccountJson.getBytes()
                    : Base64.getDecoder().decode(serviceAccountJson);
            credentialsStream = new ByteArrayInputStream(bytes);
            log.info("Firebase initialized from environment variable");
        } else {
            // Dev: load from classpath file
            credentialsStream = getClass().getResourceAsStream("/firebase-service-account.json");
            if (credentialsStream == null) {
                log.warn("firebase-service-account.json not found — Firebase phone verification disabled");
                return;
            }
            log.info("Firebase initialized from classpath:firebase-service-account.json");
        }

        FirebaseOptions options = FirebaseOptions.builder()
                .setCredentials(GoogleCredentials.fromStream(credentialsStream))
                .build();
        FirebaseApp.initializeApp(options);
        log.info("Firebase app initialized for project: commart-99e4b");
    }
}
