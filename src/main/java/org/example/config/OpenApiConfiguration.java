package org.example.config;

import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.ComposedSchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.example.common.ApiError;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

@Configuration
@Profile("!prod")
public class OpenApiConfiguration implements WebMvcConfigurer {
    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/openapi.yaml").setViewName("forward:/v3/api-docs.yaml");
    }

    @Bean
    OpenAPI byteMeApi() {
        var components = new Components().addSecuritySchemes("bearerAuth",
                new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT"));
        ModelConverters.getInstance().readAll(ApiError.class).forEach(components::addSchemas);
        var error = new Schema<>().$ref("#/components/schemas/ApiError");
        var conflict = new ComposedSchema().addAllOfItem(error).addAllOfItem(new ObjectSchema()
                .additionalProperties(true)
                .addProperty("status", new IntegerSchema()._enum(List.of(409)))
                .addProperty("code", new StringSchema()._enum(List.of("ACCOUNT_CONFLICT", "FOOD_NAME_CONFLICT",
                        "FOOD_UNAVAILABLE", "INSUFFICIENT_STOCK", "INVALID_ORDER_TRANSITION",
                        "STOCK_OVERFLOW", "CONFLICT", "CONCURRENT_UPDATE"))));
        components.addResponses("BadRequest", response("Dữ liệu không hợp lệ", error));
        components.addResponses("Unauthorized", response("Thông tin xác thực không hợp lệ", error)
                .addHeaderObject("WWW-Authenticate", new Header().schema(new StringSchema().example("Bearer"))));
        components.addResponses("Forbidden", response("Sai quyền hoặc không sở hữu tài nguyên", error));
        components.addResponses("NotFound", response("Không tìm thấy tài nguyên", error));
        components.addResponses("Conflict", response("Xung đột dữ liệu hoặc trạng thái", conflict));
        components.addResponses("UnsupportedMediaType", response("Định dạng không được hỗ trợ", error));
        components.addResponses("TooManyRequests", response("Vượt giới hạn đăng nhập", error)
                .addHeaderObject("Retry-After", new Header().description("Số giây chờ").schema(new IntegerSchema())));
        components.addResponses("ServiceUnavailable", response("Hệ thống tạm thời quá tải hoặc hết thời gian chờ cơ sở dữ liệu", error)
                .addHeaderObject("Retry-After", new Header().description("Số giây chờ").schema(new IntegerSchema())));
        components.addResponses("InternalServerError", response("Lỗi máy chủ", error));
        return new OpenAPI().info(new Info().title("ByteMe API").version("1.0.0")).components(components);
    }

    // The service validates these cross-field rules after Bean Validation.
    @Bean
    OpenApiCustomizer orderTypeRules() {
        return api -> {
            var request = api.getComponents().getSchemas().get("CreateOrderRequest");
            if (request == null) return;

            var dineIn = new ObjectSchema().title("DINE_IN").additionalProperties(true)
                    .addProperty("orderType", new StringSchema()._enum(List.of("DINE_IN")))
                    .addProperty("paymentMethod", new StringSchema()._enum(List.of("CASH", "BANK_TRANSFER")))
                    .addRequiredItem("tableNumber").addProperty("tableNumber", nonBlank());
            var delivery = new ObjectSchema().title("DELIVERY").additionalProperties(true)
                    .addProperty("orderType", new StringSchema()._enum(List.of("DELIVERY")))
                    .addProperty("paymentMethod", new StringSchema()._enum(List.of("COD", "BANK_TRANSFER")))
                    .addProperty("tableNumber", nullOnly());
            for (String field : List.of("recipientName", "shippingPhone", "shippingAddress")) {
                dineIn.addProperty(field, nullOnly());
                delivery.addRequiredItem(field).addProperty(field, nonBlank());
            }
            request.addOneOfItem(dineIn).addOneOfItem(delivery);
        };
    }

    private static Schema<String> nonBlank() {
        return new StringSchema().pattern("[^\\x00-\\x20]");
    }

    private static Schema<String> nullOnly() {
        return new StringSchema().nullable(true)._enum(java.util.Collections.singletonList(null));
    }

    private static ApiResponse response(String description, Schema<?> schema) {
        return new ApiResponse().description(description).content(new Content()
                .addMediaType("application/json", new MediaType().schema(schema)));
    }
}
