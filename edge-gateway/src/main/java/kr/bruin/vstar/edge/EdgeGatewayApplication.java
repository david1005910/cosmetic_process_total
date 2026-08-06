package kr.bruin.vstar.edge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Edge Gateway (L1) — OPC UA collection, unit snapshots, local spill buffer.
 *
 * Scheduling must be enabled explicitly: OpcUaCollector.pollRegularTags() and
 * drainSpillBuffer() are @Scheduled, and Boot does not turn scheduling on by
 * itself. Without @EnableScheduling both are dead code and the spill buffer
 * never drains.
 */
@SpringBootApplication
@EnableScheduling
public class EdgeGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(EdgeGatewayApplication.class, args);
    }
}
