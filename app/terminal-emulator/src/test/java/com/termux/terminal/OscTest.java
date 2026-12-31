package com.termux.terminal;

import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

public class OscTest {

    private TerminalEmulator emulator;
    private int colorsChanged;
    private NumberFormatException colorCallbackFailure;

    @Before
    public void setUp() {
        emulator = new TerminalEmulator(new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {
                if (colorCallbackFailure != null) throw colorCallbackFailure;
                colorsChanged++;
            }
        }, 80, 24, null, null);
        colorsChanged = 0;
    }

    @Test
    public void invalidResetColorsAreIgnored() {
        Arrays.fill(emulator.mColors.mCurrentColors, 0xff123456);
        int[] expected = emulator.mColors.mCurrentColors.clone();
        for (String parameter : new String[]{"x", "999999999999999999999", "2147483647", "-1", "256"}) {
            append("\033]104;" + parameter + "\007");
            assertArrayEquals(expected, emulator.mColors.mCurrentColors);
        }
        assertEquals(0, colorsChanged);
        append("ok");
        assertEquals("ok", emulator.getScreen().getTranscriptText());
    }

    @Test
    public void resetColorListKeepsValidEntries() {
        int[] expected = emulator.mColors.mCurrentColors.clone();
        Arrays.fill(emulator.mColors.mCurrentColors, 0xff123456);
        Arrays.fill(expected, 1, 255, 0xff123456);
        Arrays.fill(expected, 256, expected.length, 0xff123456);
        append("\033]104;0;255\007ok");
        assertArrayEquals(expected, emulator.mColors.mCurrentColors);
        assertEquals(2, colorsChanged);
        assertEquals("ok", emulator.getScreen().getTranscriptText());
    }

    @Test
    public void colorCallbackNumberFormatExceptionIsNotSwallowed() {
        colorCallbackFailure = new NumberFormatException("fixture");
        assertSame(colorCallbackFailure,
            assertThrows(NumberFormatException.class, () -> append("\033]10;#abcdef\007")));
    }

    @Test
    public void resetColorCallbackNumberFormatExceptionIsNotSwallowed() {
        colorCallbackFailure = new NumberFormatException("fixture");
        assertSame(colorCallbackFailure,
            assertThrows(NumberFormatException.class, () -> append("\033]104;0\007")));
    }

    @Test
    public void invalidEntriesDoNotHideLaterResetColors() {
        int[] expected = emulator.mColors.mCurrentColors.clone();
        Arrays.fill(emulator.mColors.mCurrentColors, 0xff123456);
        Arrays.fill(expected, 1, 255, 0xff123456);
        Arrays.fill(expected, 256, expected.length, 0xff123456);
        append("\033]104;x;0;256;;255;x\007ok");
        assertArrayEquals(expected, emulator.mColors.mCurrentColors);
        assertEquals(2, colorsChanged);
        assertEquals("ok", emulator.getScreen().getTranscriptText());
    }

    @Test
    public void emptyResetColorsResetsAll() {
        int[] expected = emulator.mColors.mCurrentColors.clone();
        Arrays.fill(emulator.mColors.mCurrentColors, 0xff123456);
        append("\033]104\007ok");
        assertArrayEquals(expected, emulator.mColors.mCurrentColors);
        assertEquals(1, colorsChanged);
        assertEquals("ok", emulator.getScreen().getTranscriptText());
    }

    private void append(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);
    }
}
