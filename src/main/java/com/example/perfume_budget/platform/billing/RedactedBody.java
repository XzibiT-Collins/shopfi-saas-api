package com.example.perfume_budget.platform.billing;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * The request body of a billing write, held as a JSON tree but PRINTED as nothing (QA M1, S2). Spring logs the converted
 * {@code @RequestBody} argument at DEBUG ("Read application/json to [...]") and every handler argument at TRACE; a bare
 * {@code JsonNode} would print the Paystack secret key there. This wrapper's {@link #toString()} is fixed text, so no log
 * line, exception message or debugger summary of the argument can carry a key, a business identity or any other value.
 * Jackson delegates to the {@code JsonNode} creator, so every parsing rule of the services is unchanged.
 */
public final class RedactedBody {

    private final JsonNode json;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public RedactedBody(JsonNode json) {
        this.json = json;
    }

    /** The body as a JSON object, or 400 "Request body is missing or malformed." (a JSON array, scalar or null). */
    public static JsonNode requireObject(RedactedBody body) {
        if (body == null || body.json == null || !body.json.isObject()) {
            throw new com.example.perfume_budget.exception.BadRequestException("Request body is missing or malformed.");
        }
        return body.json;
    }

    public JsonNode json() {
        return json;
    }

    @Override
    public String toString() {
        return "RedactedBody[**redacted**]";
    }
}
