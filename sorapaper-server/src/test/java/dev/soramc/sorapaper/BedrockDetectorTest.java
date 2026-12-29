/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.network.BedrockDetector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockDetectorTest {

    @AfterEach
    void restoreDefaultPrefix() {
        BedrockDetector.configure(BedrockDetector.DEFAULT_FLOODGATE_PREFIX);
    }

    @Test
    void detectsStandardFloodgateUuidWithoutProxyRoundtrip() {
        final UUID bedrockUuid = UUID.fromString("00000000-0000-0000-0009-01f3a8c4e912");
        final UUID javaUuid = UUID.fromString("8667ba71-b85a-4004-af54-457a9734eed7");

        assertTrue(BedrockDetector.isBedrock(bedrockUuid));
        assertFalse(BedrockDetector.isBedrock(javaUuid));
        assertFalse(BedrockDetector.isBedrock((UUID) null));
    }

    @Test
    void supportsCustomHexPrefixBitmaskAndUpperCaseInput() {
        BedrockDetector.configure("00000000-0000-0001-");

        assertTrue(BedrockDetector.isBedrock(UUID.fromString("00000000-0000-0001-abcd-1234567890ef")));
        assertFalse(BedrockDetector.isBedrock(UUID.fromString("00000000-0000-0000-abcd-1234567890ef")));

        BedrockDetector.configure("DEAD-BEEF".toLowerCase());
        assertFalse(BedrockDetector.isBedrock(UUID.fromString("deadbeef-0000-0000-0000-000000000000")));

        BedrockDetector.configure("DEADBEEF-0000-");
        assertTrue(BedrockDetector.isBedrock(UUID.fromString("deadbeef-0000-4000-8000-000000000001")));
        assertFalse(BedrockDetector.isBedrock(UUID.fromString("deadbeef-0001-4000-8000-000000000001")));
    }

    @Test
    void supportsPrefixSpanningLeastSignificantBits() {
        BedrockDetector.configure("00000000-0000-0000-0009-");

        assertTrue(BedrockDetector.isBedrock(UUID.fromString("00000000-0000-0000-0009-01f3a8c4e912")));
        assertFalse(BedrockDetector.isBedrock(UUID.fromString("00000000-0000-0000-000a-01f3a8c4e912")));
    }

    @Test
    void blankOrNullPrefixDisablesDetectionCleanly() {
        final UUID bedrockUuid = UUID.fromString("00000000-0000-0000-0009-01f3a8c4e912");

        BedrockDetector.configure("");
        assertEquals("", BedrockDetector.getConfiguredPrefix());
        assertFalse(BedrockDetector.isBedrock(bedrockUuid));

        BedrockDetector.configure(null);
        assertFalse(BedrockDetector.isBedrock(bedrockUuid));
    }

    @Test
    void statelessOverloadRespectsExplicitPrefix() {
        final UUID bedrockUuid = UUID.fromString("00000000-0000-0000-0009-01f3a8c4e912");
        final UUID customUuid = UUID.fromString("11111111-2222-3333-4444-555555555555");

        assertTrue(BedrockDetector.isBedrock(bedrockUuid, BedrockDetector.DEFAULT_FLOODGATE_PREFIX));
        assertTrue(BedrockDetector.isBedrock(customUuid, "11111111-2222-"));
        assertFalse(BedrockDetector.isBedrock(customUuid, BedrockDetector.DEFAULT_FLOODGATE_PREFIX));
        assertFalse(BedrockDetector.isBedrock(customUuid, ""));
        assertFalse(BedrockDetector.isBedrock(customUuid, null));
    }
}
