package com.seon.seonsql.net;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class WarningGateTest {
    @Test
    @DisplayName("One warning passes per interval and says how many were held back before it")
    void onePerInterval() throws InterruptedException {
        // given
        WarningGate gate = new WarningGate(200);

        // when
        String first = gate.pass();
        String second = gate.pass();
        String third = gate.pass();
        Thread.sleep(250);
        String afterInterval = gate.pass();
        Thread.sleep(250);
        String afterQuietInterval = gate.pass();

        // then
        assertEquals("", first);
        assertNull(second);
        assertNull(third);
        assertEquals(" (2 more since the last warning)", afterInterval);
        assertEquals("", afterQuietInterval);
    }
}
