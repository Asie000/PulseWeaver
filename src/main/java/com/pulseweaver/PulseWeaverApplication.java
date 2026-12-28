package com.pulseweaver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.nio.file.Files;
import java.nio.file.Path;

@SpringBootApplication
@EnableScheduling
public class PulseWeaverApplication {

    public static void main(String[] args) throws Exception {
        String dbPath = System.getenv().getOrDefault("PULSE_DB_PATH", "./data/pulseweaver.db");
        Path p = Path.of(dbPath).toAbsolutePath().normalize();
        if (p.getParent() != null) {
            Files.createDirectories(p.getParent());
        }
        Files.createDirectories(Path.of("./data/exports"));
        SpringApplication.run(PulseWeaverApplication.class, args);
    }
}
