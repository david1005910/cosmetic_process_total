package kr.bruin.vstar.edge.config;

import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.api.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.api.identity.IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.api.identity.UsernameProvider;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * OPC UA client wiring.
 *
 * Read-only by construction. Constitution I draws a hard line at the control
 * boundary: nothing above the PLC participates in millisecond-level control, and
 * the only write this platform is ever permitted is a recipe parameter download.
 * This client subscribes and reads; it holds no write path.
 *
 * The endpoint is configuration, not code — switching from the simulator to real
 * equipment is an OPCUA_ENDPOINT change and nothing else.
 */
@Slf4j
@Configuration
public class OpcUaConfig {

    @Value("${opcua.endpoint:opc.tcp://plc-simulator:4840/vstar/}")
    private String endpointUrl;

    @Value("${opcua.security:None}")
    private String securityPolicy;

    @Value("${opcua.user:}")
    private String username;

    @Value("${opcua.password:}")
    private String password;

    @Value("${opcua.application-name:V-STAR Edge Gateway}")
    private String applicationName;

    @Value("${opcua.request-timeout-ms:10000}")
    private int requestTimeoutMs;

    /**
     * Builds the client without connecting.
     *
     * Connecting happens in {@code OpcUaCollector}'s @PostConstruct, which
     * handles failure by flipping the spill buffer to offline mode. Connecting
     * here instead would make an unreachable PLC a startup failure, and a
     * gateway that refuses to boot cannot buffer anything — the opposite of
     * Principle II.
     */
    @Bean
    public OpcUaClient opcUaClient() throws Exception {
        SecurityPolicy policy = resolvePolicy(securityPolicy);
        IdentityProvider identity = (username == null || username.isBlank())
            ? new AnonymousProvider()
            : new UsernameProvider(username, password);

        log.info("Configuring OPC UA client: endpoint={} security={} identity={}",
            endpointUrl, policy, (username == null || username.isBlank()) ? "anonymous" : username);

        return OpcUaClient.create(
            endpointUrl,
            endpoints -> selectEndpoint(endpoints, policy),
            configBuilder -> configBuilder
                .setApplicationName(LocalizedText.english(applicationName))
                .setApplicationUri("urn:kr:bruin:vstar:edge-gateway")
                .setIdentityProvider(identity)
                .setRequestTimeout(org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger
                    .valueOf(requestTimeoutMs))
                .build()
        );
    }

    /**
     * Picks an endpoint matching the requested policy.
     *
     * Falls back to whatever the server offers rather than failing outright: a
     * gateway that cannot negotiate security still needs to come up, log the
     * mismatch and let the operator see it, instead of crash-looping silently.
     */
    private java.util.Optional<EndpointDescription> selectEndpoint(List<EndpointDescription> endpoints,
                                                                   SecurityPolicy wanted) {
        java.util.Optional<EndpointDescription> match = endpoints.stream()
            .filter(e -> e.getSecurityPolicyUri().equals(wanted.getUri()))
            .findFirst();

        if (match.isPresent()) {
            return match;
        }

        log.warn("No OPC UA endpoint offers security policy {}; falling back to the first advertised endpoint",
            wanted);
        return endpoints.stream().findFirst();
    }

    private SecurityPolicy resolvePolicy(String configured) {
        if (configured == null || configured.isBlank() || "None".equalsIgnoreCase(configured)) {
            return SecurityPolicy.None;
        }
        try {
            return SecurityPolicy.valueOf(configured.trim());
        } catch (IllegalArgumentException e) {
            log.warn("Unknown OPCUA_SECURITY value '{}'; defaulting to None", configured);
            return SecurityPolicy.None;
        }
    }
}
