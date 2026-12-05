package org.liberationdata.fornax.sd;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What Sd's default log sink prints of a line stable-diffusion.cpp logged, which may name a file or carry text from a
 * model file a stranger made: control and bidi characters as {@code ?}, as the native shims print theirs. No natives.
 */
class EngineLogTest {

    /** What EngineLog.print writes to stderr for an error line. */
    static String printed(String text) {
        PrintStream err = System.err;
        var out = new ByteArrayOutputStream();
        System.setErr(new PrintStream(out, true, StandardCharsets.UTF_8));
        try { EngineLog.print(3, text); } finally { System.setErr(err); }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void anErrorLineIsPrintedWithoutWhatWouldDriveTheTerminal() {
        assertEquals("unknown tensor '?[2J?[Hname'\n", printed("unknown tensor '\u001b[2J\u001b[Hname'\n"));
        assertEquals("a?]8;;https://x.example/?b?]8;;?\\c", printed("a\u001b]8;;https://x.example/\u0007b\u001b]8;;\u001b\\c"));
        assertEquals("a?2Jb", printed("a\u009b2Jb"));
        assertEquals("model?fuggu.exe", printed("model\u202efuggu.exe"));
        for (char c : "\u061c\u200e\u200f\u2028\u2029\u202a\u202e\u2066\u2069\u007f\r\b".toCharArray())
            assertEquals("a?b", printed("a" + c + "b"), "U+" + Integer.toHexString(c));
    }

    @Test
    void textIsKeptAndSoAreTheTabAndTheFinalNewline() {
        assertEquals("Größe 模型 🙂.gguf\tok\n", printed("Größe 模型 🙂.gguf\tok\n"));
    }

    /** A message of several lines: as the CLI's Fmt.message, each later line indented unless it is already, or empty. */
    @Test
    void laterLinesAreIndentedSoNonePassesForALineOfItsOwn() {
        assertEquals("a\n  fornax: done\n", printed("a\nfornax: done\n"));
        assertEquals("a:\n  b\n", printed("a:\n  b\n"));
        assertEquals("a\n\tb\n   c", printed("a\n\tb\n c"));
        assertEquals("error: unexpected character: ;\n  ...{{ x ; }}...\n        ^\n",
                printed("error: unexpected character: ;\n...{{ x ; }}...\n        ^\n"));
        assertEquals("a?\n  b?\n", printed("a\r\nb\r\n"));
        assertEquals("a\n\n  b\n\n", printed("a\n\nb\n\n"));
        assertEquals("a\n  ?[2Jb", printed("a\n\u001b[2Jb"));
    }

    @Test
    void whatIsntValidUtf8IsAQuestionMark() {
        // The upcall's text is decoded from UTF-8, which turns a byte that isn't part of it into U+FFFD.
        assertEquals("a?b", printed("a\ufffdb"));
    }
}
