package dev.graphharness.llm;

import static org.junit.jupiter.api.Assertions.*;
import java.net.URI;
import java.net.http.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties={"harness.api.token=owner-example","HARNESS_PROVIDER_TURN_TOKEN=gateway-example"})
class ProviderTurnEndpointTest {
    @LocalServerPort int port;
    @Test void inferenceCredentialIsScopedToOneMethodAndPath() throws Exception {
        try (var client=HttpClient.newHttpClient()) {
            assertEquals(401,post(client,"turns","owner-example").statusCode());
            assertEquals(401,post(client,"chatgpt/sign-in","gateway-example").statusCode());
            var invalid=post(client,"turns","gateway-example");
            assertEquals(400,invalid.statusCode());
            assertTrue(invalid.body().contains("invalid_request"));
        }
    }

    private HttpResponse<String> post(HttpClient client,String path,String key) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/llm/"+path))
            .header("Authorization","Bearer "+key).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        return client.send(request,HttpResponse.BodyHandlers.ofString());
    }
}
