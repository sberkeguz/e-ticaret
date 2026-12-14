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

/** Aç/kapat düğmesinin durum kuralları (RabbitMQ'suz). */
class ReviewAiPowerTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final MutableClock clock = new MutableClock();
    private final ReviewAiPower power = new ReviewAiPower(mock(RabbitTemplate.class), json, true, clock);

    @Test
    void startsClosedAndSendsNothing() {
        assertFalse(power.wanted());
        assertEquals(State.OFF, power.state());
        assertFalse(power.requestsAllowed());
    }

    @Test
    void withoutTheButtonRequestsGoAsBefore() {
        ReviewAiPower off = new ReviewAiPower(mock(RabbitTemplate.class), json, false, clock);
        assertEquals(State.DISABLED, off.state());
        assertTrue(off.requestsAllowed());
    }

    @ParameterizedTest
    @CsvSource({
            "true,  OFF, STARTING", "true,  STARTING, STARTING", "true,  ON, ON", "true,  STOPPING, STARTING",
            "true,  ERROR, ERROR",
            "false, OFF, OFF", "false, STARTING, STOPPING", "false, ON, STOPPING", "false, STOPPING, STOPPING",
            "false, ERROR, OFF"})
    void stateComesFromWishAndReport(boolean wanted, Reported reported, State expected) {
        power.set(wanted);
        power.reported(reported);
        assertEquals(expected, power.state());
        assertEquals(expected == State.ON, power.requestsAllowed());
    }

    @Test
    void silentServiceIsShownAndGetsNoRequests() {
        power.set(true);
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
        power.set(true);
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
