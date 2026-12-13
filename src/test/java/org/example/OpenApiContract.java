package org.example;

import java.nio.charset.StandardCharsets;
import com.atlassian.oai.validator.OpenApiInteractionValidator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;

import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

final class OpenApiContract {
    static ResultMatcher from(MockMvc http) throws Exception {
        String specification = http.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return openApi().isValid(OpenApiInteractionValidator.createForInlineApiSpecification(specification).build());
    }
}
