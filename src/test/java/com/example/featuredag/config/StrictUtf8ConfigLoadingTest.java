package com.example.featuredag.config;

import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Verifies strict UTF-8 decoding/encoding parity with Java 11 Files.readString/writeString. */
public final class StrictUtf8ConfigLoadingTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void malformedUtf8ConfigFileIsRejectedWithMalformedInputException() throws IOException {
        String validJson = "{\"features\":[{\"name\":\"score\",\"type\":\"INT\",\"store_name\":\"scoreX\"}]}";
        byte[] corrupted = validJson.getBytes(StandardCharsets.UTF_8);
        int markerIndex = validJson.indexOf("scoreX") + "score".length();
        corrupted[markerIndex] = (byte) 0xFF;

        Path file = temporaryFolder.newFile("corrupted-config.json").toPath();
        Files.write(file, corrupted);

        assertThrows(MalformedInputException.class,
                () -> Jdk8Compat.readString(file, StandardCharsets.UTF_8));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> FeatureConfigLoader.load(file));
        assertTrue("Expected MalformedInputException cause, got: " + error.getCause(),
                error.getCause() instanceof MalformedInputException);
    }

    @Test
    public void validUtf8ConfigFileRoundTripsCleanly() throws IOException {
        String validJson = "{\"features\":[{\"name\":\"score\",\"type\":\"INT\",\"store_name\":\"score_中文\"}]}";
        Path file = temporaryFolder.newFile("valid-config.json").toPath();
        Jdk8Compat.writeString(file, validJson, StandardCharsets.UTF_8);

        assertEquals(validJson, Jdk8Compat.readString(file, StandardCharsets.UTF_8));
        FeatureSetConfig loaded = FeatureConfigLoader.load(file);
        assertEquals("score_中文", loaded.features().get(0).storeName());
    }

    @Test
    public void writeStringRejectsUnpairedSurrogateInUtf8() throws IOException {
        Path file = temporaryFolder.newFile("bad-surrogate.txt").toPath();
        assertThrows(MalformedInputException.class,
                () -> Jdk8Compat.writeString(file, "bad-\uD800-char", StandardCharsets.UTF_8));
    }
}
