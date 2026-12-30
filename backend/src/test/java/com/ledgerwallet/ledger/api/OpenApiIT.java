package com.ledgerwallet.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.ApiTestBase;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * The committed {@code openapi.json} describes the API as it is now. The other tests check what it
 * must say, because a wrong document can be committed as easily as a right one.
 */
@TestPropertySource(properties = "springdoc.api-docs.enabled=true")
class OpenApiIT extends ApiTestBase {

  private static final Path COMMITTED = Path.of("openapi.json");
  private static final String UPDATE = "make test T=OpenApiIT UPDATE_OPENAPI=true";

  @Test
  void theCommittedDocumentIsCurrent() throws IOException {
    String current = document() + "\n";
    if ("true".equals(System.getenv("UPDATE_OPENAPI"))) {
      Files.writeString(COMMITTED, current);
    }

    assertThat(Files.readString(COMMITTED))
        .as("openapi.json is out of date. To update it, run: %s", UPDATE)
        .isEqualTo(current);
  }

  @Test
  void itListsTheApiAndNothingFromTheTests() {
    assertThat(JsonPath.<Map<String, Object>>read(document(), "$.paths"))
        .containsOnlyKeys(
            "/v1/me",
            "/v1/recipients/{username}",
            "/v1/accounts/{id}",
            "/v1/accounts/{id}/activity",
            "/v1/deposits",
            "/v1/transfers",
            "/v1/transfers/{id}",
            "/v1/transfers/{id}/refunds",
            "/v1/holds",
            "/v1/holds/{id}",
            "/v1/holds/{id}/capture",
            "/v1/holds/{id}/release",
            "/v1/entries/{id}/reversal");
  }

  @Test
  void everyPostRequiresAKeyAndEveryRequestAToken() {
    String document = document();

    List<Object> posts = JsonPath.read(document, "$.paths.*.post");
    List<Object> requiredKeys =
        JsonPath.read(
            document,
            "$.paths.*.post.parameters[?(@.name == 'Idempotency-Key' && @.in == 'header'"
                + " && @.required == true)]");
    assertThat(posts).hasSize(7);
    assertThat(requiredKeys).hasSameSizeAs(posts);
    assertThat(JsonPath.<String>read(document, "$.components.securitySchemes.accessToken.scheme"))
        .isEqualTo("bearer");
    assertThat(JsonPath.<List<Object>>read(document, "$.security[*].accessToken")).hasSize(1);
  }

  @Test
  void everyRateLimitedRequestSaysSo() {
    assertThat(
            JsonPath.<List<Object>>read(
                document(), "$.paths.*.*.responses.429.headers.Retry-After.schema"))
        .hasSize(8); // every POST, and the username lookup
  }

  @Test
  void everyAmountIsA64BitInteger() {
    List<Map<String, Object>> schemas = JsonPath.read(document(), "$.components.schemas.*");

    List<Map<?, ?>> amounts =
        schemas.stream()
            .flatMap(schema -> ((Map<?, ?>) schema.get("properties")).entrySet().stream())
            .filter(property -> property.getKey().toString().endsWith("Minor"))
            .<Map<?, ?>>map(property -> (Map<?, ?>) property.getValue())
            .toList();
    assertThat(amounts)
        .hasSizeGreaterThan(10)
        .allSatisfy(amount -> {
          assertThat(amount.get("type")).isEqualTo("integer");
          assertThat(amount.get("format")).isEqualTo("int64");
        });
  }

  @Test
  void everyErrorHasTheProblemFormatAndEveryReferenceResolves() {
    String document = document();

    List<Map<String, Map<String, Object>>> responses =
        JsonPath.read(document, "$.paths.*.*.responses");
    assertThat(responses).hasSize(14);
    for (Map<String, Map<String, Object>> byStatus : responses) {
      assertThat(byStatus).containsKeys("200", "400", "401", "500", "503");
      byStatus.forEach((status, response) ->
          assertThat(((Map<?, ?>) response.get("content")).keySet().toString())
              .isEqualTo(
                  status.equals("200") ? "[application/json]" : "[application/problem+json]"));
    }
    Map<String, Object> schemas = JsonPath.read(document, "$.components.schemas");
    assertThat(
            Pattern.compile("#/components/schemas/(\\w+)")
                .matcher(document)
                .results()
                .map(reference -> reference.group(1)))
        .contains("ApiProblem")
        .allMatch(schemas::containsKey);
  }

  private String document() {
    HttpResponse<String> response =
        get("/v3/api-docs", TestIssuer.token(UUID.randomUUID(), "tess", "Tess Example"));
    assertThat(response.statusCode()).isEqualTo(200);
    return response.body();
  }
}
