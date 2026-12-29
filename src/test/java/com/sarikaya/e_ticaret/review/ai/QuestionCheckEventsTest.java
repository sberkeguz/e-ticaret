package com.sarikaya.e_ticaret.review.ai;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** QuestionChecked okuyucusu: geçerli olay okunur, bozuk olan DLQ'ya gider. */
class QuestionCheckEventsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ID = "56fedcf6-8152-52e0-93bb-a20da2c55827";
    private static final String KEY = ReviewAiTopology.QUESTION_CHECKED_ROUTING_KEY;

    private static byte[] body(String data) {
        return ("{\"messageId\":\"" + ID + "\",\"type\":\"QuestionChecked\",\"version\":1,"
                + "\"occurredAt\":\"2026-12-16T03:15:31.456Z\",\"data\":" + data + "}").getBytes(StandardCharsets.UTF_8);
    }

    private static final String GOOD = "{\"questionId\":7,\"offensiveScore\":0.993,\"offensive\":true,\"modelVersion\":\"kufur-v2\"}";

    @Test
    void validEventIsRead() {
        QuestionCheckEvents.Checked c = QuestionCheckEvents.parse(JSON, body(GOOD), KEY, "QuestionChecked", ID);
        assertEquals(7, c.questionId());
        assertEquals(0.993, c.offensiveScore(), 1e-9);
        assertTrue(c.offensive());
        assertTrue(QuestionCheckEvents.isQuestionMessage(JSON, body(GOOD), KEY));
        assertTrue(QuestionCheckEvents.isQuestionMessage(JSON, body(GOOD), ReviewAiTopology.EVENTS_QUEUE));
        assertFalse(QuestionCheckEvents.isQuestionMessage(JSON, body(GOOD), "review.analysis.completed"));
        assertNull(c.topics()); // eski servis konu göndermez

        String withTopics = "{\"questionId\":7,\"offensiveScore\":0.01,\"offensive\":false,\"topics\":[\"BED\",\"AI-1A2B3C4D\"],"
                + "\"modelVersion\":\"kufur-v2+konu-v9\"}";
        assertEquals(java.util.List.of("BED", "AI-1A2B3C4D"),
                QuestionCheckEvents.parse(JSON, body(withTopics), KEY, null, null).topics());
    }

    @Test
    void brokenEventsGoToDeadLetters() {
        for (String data : new String[]{
                "{\"questionId\":0,\"offensiveScore\":0.5,\"offensive\":false,\"modelVersion\":\"k\"}",
                "{\"questionId\":\"7\",\"offensiveScore\":0.5,\"offensive\":false,\"modelVersion\":\"k\"}",
                "{\"questionId\":7,\"offensiveScore\":1.5,\"offensive\":false,\"modelVersion\":\"k\"}",
                "{\"questionId\":7,\"offensiveScore\":0.5,\"offensive\":\"evet\",\"modelVersion\":\"k\"}",
                "{\"questionId\":7,\"offensiveScore\":0.5,\"offensive\":false,\"modelVersion\":\"k k\"}",
                "{\"questionId\":7,\"offensiveScore\":0.5,\"offensive\":false,\"topics\":\"BED\",\"modelVersion\":\"k\"}",
                "{\"questionId\":7,\"offensiveScore\":0.5,\"offensive\":false,\"topics\":[\"bed\"],\"modelVersion\":\"k\"}",
                "{\"questionId\":7,\"offensiveScore\":0.5,\"offensive\":false,\"topics\":[\"BED\",\"BED\"],\"modelVersion\":\"k\"}"}) {
            assertThrows(ReviewAiEventException.class, () -> QuestionCheckEvents.parse(JSON, body(data), KEY, null, null), data);
        }
        assertThrows(ReviewAiEventException.class,
                () -> QuestionCheckEvents.parse(JSON, body(GOOD), "review.analysis.completed", null, null));
        assertThrows(ReviewAiEventException.class,
                () -> QuestionCheckEvents.parse(JSON, body(GOOD), KEY, "ReviewAnalyzed", null));
        assertThrows(ReviewAiEventException.class,
                () -> QuestionCheckEvents.parse(JSON, body(GOOD), KEY, null, "6f1c2a9e-3b7d-4c1e-9a55-0d2f7b8e4c10"));
    }
}
