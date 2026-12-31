package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class AccountApiTest extends AbstractIntegrationTest {

    @Test
    void createAccountStartsAtZeroAndCanBeFetched() throws Exception {
        HttpResponse<String> created = postJson("/accounts", "{\"ownerName\":\"Alice\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.headers().firstValue("Content-Type")).hasValueSatisfying(
                value -> assertThat(value).startsWith("application/json"));
        JsonNode body = json(created.body());
        long id = body.get("id").longValue();
        assertThat(id).isGreaterThan(1L);
        assertThat(body.get("ownerName").asText()).isEqualTo("Alice");
        assertThat(body.get("balance").longValue()).isZero();
        assertThat(body.get("allowNegative").booleanValue()).isFalse();
        assertThat(body.get("createdAt").asText()).isNotBlank();

        HttpResponse<String> fetched = get("/accounts/" + id);
        assertThat(fetched.statusCode()).isEqualTo(200);
        JsonNode fetchedBody = json(fetched.body());
        assertThat(fetchedBody.get("id").longValue()).isEqualTo(id);
        assertThat(fetchedBody.get("ownerName").asText()).isEqualTo("Alice");
        assertThat(fetchedBody.get("balance").longValue()).isZero();
    }

    @Test
    void createAccountRejectsBlankOrMissingOwnerNameWithProblemDetail() throws Exception {
        for (String body : List.of("{\"ownerName\":\"\"}", "{\"ownerName\":\"   \"}", "{}", "not-json")) {
            HttpResponse<String> response = postJson("/accounts", body);
            assertThat(response.statusCode()).as("body=%s", body).isEqualTo(400);
            assertThat(response.headers().firstValue("Content-Type"))
                    .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
            JsonNode problem = json(response.body());
            assertThat(problem.get("status").intValue()).isEqualTo(400);
            assertThat(problem.get("title").asText()).isEqualTo("Bad Request");
            assertThat(problem.get("detail").asText()).isNotBlank();
        }
    }

    @Test
    void unknownAccountReturns404ProblemDetail() throws Exception {
        HttpResponse<String> response = get("/accounts/999999");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
        JsonNode problem = json(response.body());
        assertThat(problem.get("status").intValue()).isEqualTo(404);
        assertThat(problem.get("title").asText()).isEqualTo("Not Found");

        HttpResponse<String> entries = get("/accounts/999999/entries");
        assertThat(entries.statusCode()).isEqualTo(404);
    }

    @Test
    void entriesArePaginatedAndOrderedNewestFirst() throws Exception {
        long alice = createAccount("Alice");
        long[] amounts = {100L, 200L, 300L, 400L, 500L};
        for (int i = 0; i < amounts.length; i++) {
            seedTransfer(1L, alice, amounts[i], "seed-entry-" + i);
        }

        HttpResponse<String> firstPage = get("/accounts/" + alice + "/entries");
        assertThat(firstPage.statusCode()).isEqualTo(200);
        JsonNode first = json(firstPage.body());
        assertThat(first.get("page").intValue()).isZero();
        assertThat(first.get("size").intValue()).isEqualTo(20);
        assertThat(first.get("totalElements").longValue()).isEqualTo(5L);
        assertThat(first.get("entries").size()).isEqualTo(5);
        assertThat(entryAmounts(first)).containsExactly(500L, 400L, 300L, 200L, 100L);
        assertThat(first.get("entries").get(0).get("accountId").longValue()).isEqualTo(alice);
        assertThat(first.get("entries").get(0).get("transferId").asText()).isNotBlank();

        HttpResponse<String> secondPage = get("/accounts/" + alice + "/entries?page=1&size=2");
        assertThat(secondPage.statusCode()).isEqualTo(200);
        JsonNode second = json(secondPage.body());
        assertThat(second.get("page").intValue()).isEqualTo(1);
        assertThat(second.get("size").intValue()).isEqualTo(2);
        assertThat(second.get("totalElements").longValue()).isEqualTo(5L);
        assertThat(entryAmounts(second)).containsExactly(300L, 200L);

        HttpResponse<String> lastPage = get("/accounts/" + alice + "/entries?page=2&size=2");
        assertThat(lastPage.statusCode()).isEqualTo(200);
        assertThat(entryAmounts(json(lastPage.body()))).containsExactly(100L);

        HttpResponse<String> beyond = get("/accounts/" + alice + "/entries?page=3&size=2");
        assertThat(beyond.statusCode()).isEqualTo(200);
        assertThat(json(beyond.body()).get("entries").size()).isZero();
    }

    @Test
    void invalidPaginationParametersReturn400() throws Exception {
        long alice = createAccount("Alice");

        assertThat(get("/accounts/" + alice + "/entries?page=-1").statusCode()).isEqualTo(400);
        assertThat(get("/accounts/" + alice + "/entries?size=0").statusCode()).isEqualTo(400);
        assertThat(get("/accounts/" + alice + "/entries?size=101").statusCode()).isEqualTo(400);
        assertThat(get("/accounts/" + alice + "/entries?page=abc").statusCode()).isEqualTo(400);
    }

    private List<Long> entryAmounts(JsonNode page) {
        List<Long> amounts = new ArrayList<>();
        for (JsonNode entry : page.get("entries")) {
            amounts.add(entry.get("amount").longValue());
        }
        return amounts;
    }
}
