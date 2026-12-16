package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.review.ai.ReviewAiPower.Reported;
import com.sarikaya.e_ticaret.review.ai.ReviewAiPower.State;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Servis durumu ve özet düğmesi kuralları (RabbitMQ'suz). Sahip 2026-12-16: servis hep açık, düğme yalnız özet. */
class ReviewAiPowerTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final MutableClock clock = new MutableClock();
    private final ReviewAiPower power = new ReviewAiPower(mock(RabbitTemplate.class), json, true, clock);

    @Test
    void startsWaitingForTheServiceWithSummaryOff() {
        assertFalse(power.summaryOn());
        assertEquals(State.STARTING, power.state());
        assertFalse(power.requestsAllowed());
        assertFalse(power.summaryAllowed());
    }

    @Test
    void serviceRunsWithoutTheButtonButSummaryWaitsForIt() {
        power.reported(Reported.ON);
        assertTrue(power.requestsAllowed());
        assertFalse(power.summaryAllowed());
        power.setSummary(true);
        assertTrue(power.summaryAllowed());
        power.reported(Reported.ERROR);
        assertFalse(power.summaryAllowed(), "servis hazır değilken özet de gitmez");
        power.reported(Reported.ON);
        power.setSummary(false);
        assertTrue(power.requestsAllowed(), "özet kapanınca analiz sürer");
        assertFalse(power.summaryAllowed());
    }

    @Test
    void withoutTheButtonRequestsAndSummariesGoAsBefore() {
        ReviewAiPower off = new ReviewAiPower(mock(RabbitTemplate.class), json, false, clock);
        assertEquals(State.DISABLED, off.state());
        assertTrue(off.requestsAllowed());
        assertTrue(off.summaryAllowed());
    }

    @ParameterizedTest
    @CsvSource({
            "true,  OFF, STARTING", "true,  STARTING, STARTING", "true,  ON, ON", "true,  STOPPING, STARTING",
            "true,  ERROR, ERROR",
            "false, OFF, STARTING", "false, STARTING, STARTING", "false, ON, ON", "false, STOPPING, STARTING",
            "false, ERROR, ERROR"})
    void stateComesFromTheReportOnlyNotFromTheSummaryButton(boolean summary, Reported reported, State expected) {
        power.setSummary(summary);
        power.reported(reported);
        assertEquals(expected, power.state());
        assertEquals(expected == State.ON, power.requestsAllowed());
        assertEquals(expected == State.ON && summary, power.summaryAllowed());
    }

    @Test
    void silentServiceIsShownAndGetsNoRequests() {
        power.setSummary(true);
        power.reported(Reported.ON);
        clock.now = clock.now.plus(ReviewAiPower.STALE_AFTER);
        assertEquals(State.ON, power.state());
        clock.now = clock.now.plusMillis(1);
        assertEquals(State.NO_RESPONSE, power.state());
        assertFalse(power.requestsAllowed());
        power.reported(Reported.ON);
        assertEquals(State.ON, power.state());
    }

    @Test
    void neverReportedServiceIsSilentAfterTheGracePeriod() {
        clock.now = clock.now.plus(ReviewAiPower.STALE_AFTER).plus(Duration.ofMillis(1));
        assertEquals(State.NO_RESPONSE, power.state());
    }

    @Test
    void unknownReportsAreIgnored() {
        ReviewAiStatusListener listener = new ReviewAiStatusListener(power, json);
        power.setSummary(true);
        for (String body : new String[]{"", "{", "[]", "{\"type\":\"X\",\"version\":1,\"data\":{\"state\":\"ON\"}}",
                "{\"type\":\"ReviewAiStatusReported\",\"version\":2,\"data\":{\"state\":\"ON\"}}",
                "{\"type\":\"ReviewAiStatusReported\",\"version\":1,\"data\":{\"state\":\"YOK\"}}"}) {
            listener.onMessage(new Message(body.getBytes(StandardCharsets.UTF_8), new MessageProperties()));
            assertEquals(State.STARTING, power.state(), body);
        }
        listener.onMessage(new Message("{\"type\":\"ReviewAiStatusReported\",\"version\":1,\"data\":{\"state\":\"ON\",\"detail\":null}}"
                .getBytes(StandardCharsets.UTF_8), new MessageProperties()));
        assertEquals(State.ON, power.state());
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-12T02:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
