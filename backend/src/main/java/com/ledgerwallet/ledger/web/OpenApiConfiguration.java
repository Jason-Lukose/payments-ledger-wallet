package com.ledgerwallet.ledger.web;

import com.ledgerwallet.ledger.service.MoneyResult;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import java.lang.annotation.Annotation;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.method.HandlerMethod;

/**
 * What springdoc cannot find out by itself: how to sign in, and the errors. Only the test that
 * writes and checks {@code openapi.json} turns this on.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("springdoc.api-docs.enabled")
class OpenApiConfiguration {

  private static final String TOKEN = "accessToken";

  @Bean
  OpenAPI document() {
    Components components = new Components();
    components.addSecuritySchemes(
        TOKEN,
        new SecurityScheme()
            .type(SecurityScheme.Type.HTTP)
            .scheme("bearer")
            .bearerFormat("JWT")
            .description("An access token from Keycloak"));
    return new OpenAPI()
        .info(
            new Info()
                .title("Payments ledger")
                .version("v1")
                .description(
                    "Test money only. Amounts are integers in the currency's smallest unit. "
                        + "Repeating a request with the same Idempotency-Key returns the first "
                        + "answer and moves nothing."))
        // Otherwise springdoc fills in the address and port that it happens to run on.
        .servers(List.of(new Server().url("/")))
        .components(components)
        .security(List.of(new SecurityRequirement().addList(TOKEN)));
  }

  /**
   * Marks every field of a record as always present, apart from the {@code @Nullable} ones, which
   * are left out when they are null. Generated clients then don't have to treat all of them as
   * optional.
   */
  @Bean
  ModelConverter requiredFields() {
    return (type, context, chain) -> {
      Schema<?> resolved = chain.next().resolve(type, context, chain);
      Class<?> model = Json.mapper().constructType(type.getType()).getRawClass();
      Schema<?> schema = context.getDefinedModels().get(model.getSimpleName());
      if (model.isRecord() && schema != null) {
        schema.setRequired(
            Stream.of(model.getRecordComponents())
                .filter(field -> !field.getAnnotatedType().isAnnotationPresent(Nullable.class))
                .map(RecordComponent::getName)
                .toList());
      }
      return resolved;
    };
  }

  /** No controller method mentions the error format, so springdoc would not describe it. */
  @Bean
  OpenApiCustomizer errorFormat() {
    return document ->
        ModelConverters.getInstance(true)
            .readAll(ApiProblem.class)
            .forEach(document.getComponents()::addSchemas);
  }

  /** Lists an endpoint's error codes under their status. */
  @Bean
  OperationCustomizer errors() {
    return (operation, method) -> {
      SortedMap<Integer, List<String>> codes = new TreeMap<>();
      errorsOf(method)
          .forEach(problem ->
              codes.computeIfAbsent(problem.status(), _ -> new ArrayList<>()).add(problem.code()));
      codes.forEach((status, names) ->
          operation
              .getResponses()
              .addApiResponse(status.toString(), response(String.join(", ", names))));
      ApiResponse tooMany = operation.getResponses().get("429");
      if (tooMany != null) {
        tooMany.addHeaderObject(
            HttpHeaders.RETRY_AFTER,
            new Header().description("Seconds to wait").schema(new IntegerSchema()));
      }
      return operation;
    };
  }

  private static List<ApiProblem> errorsOf(HandlerMethod method) {
    List<ErrorCode> errors =
        new ArrayList<>(
            List.of(
                ErrorCode.MALFORMED_REQUEST,
                ErrorCode.UNAUTHENTICATED,
                ErrorCode.INTERNAL_ERROR,
                ErrorCode.SERVICE_UNAVAILABLE,
                ErrorCode.SIGN_IN_UNAVAILABLE));
    List<MoneyResult.Code> stored = new ArrayList<>();
    if (has(method, RequestHeader.class)) { // Idempotency-Key, the only header that is read
      errors.addAll(
          List.of(
              ErrorCode.MISSING_HEADER,
              ErrorCode.VALIDATION_FAILED,
              ErrorCode.REQUEST_IN_PROGRESS,
              ErrorCode.TOO_MANY_REQUESTS));
      stored.add(MoneyResult.Code.IDEMPOTENCY_KEY_REUSED);
    }
    if (has(method, RequestBody.class)) {
      errors.addAll(List.of(ErrorCode.PAYLOAD_TOO_LARGE, ErrorCode.UNSUPPORTED_MEDIA_TYPE));
    }
    Refusals own = method.getMethodAnnotation(Refusals.class);
    if (own != null) {
      errors.addAll(List.of(own.value()));
      stored.addAll(List.of(own.stored()));
    }
    List<ApiProblem> problems = new ArrayList<>();
    errors.forEach(code -> problems.add(code.problem()));
    stored.forEach(code -> problems.add(MoneyErrors.problem(code)));
    return problems;
  }

  private static boolean has(HandlerMethod method, Class<? extends Annotation> annotation) {
    return Stream.of(method.getMethodParameters())
        .anyMatch(parameter -> parameter.hasParameterAnnotation(annotation));
  }

  private static ApiResponse response(String codes) {
    Schema<?> problem = new Schema<>().$ref("#/components/schemas/ApiProblem");
    return new ApiResponse()
        .description(codes)
        .content(
            new Content()
                .addMediaType("application/problem+json", new MediaType().schema(problem)));
  }
}
