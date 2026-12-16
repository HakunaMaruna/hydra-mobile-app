package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class SearchTokensTest {

    @Test public void foldLowercasesTrimsAndFoldsYo() {
        assertEquals("елка", SearchTokens.fold("  ЁЛКА "));
        assertEquals("", SearchTokens.fold(null));
        assertEquals("hydra", SearchTokens.fold("Hydra"));
    }

    @Test public void normTagStripsHashAndPunctuation() {
        assertEquals("новости", SearchTokens.normTag("#Новости,"));
        assertEquals("news", SearchTokens.normTag("##News!"));
        assertEquals("спорт", SearchTokens.normTag("спорт."));
        assertEquals("", SearchTokens.normTag(""));
        assertEquals("", SearchTokens.normTag("#"));
        assertEquals("", SearchTokens.normTag("не тег$"));
        assertEquals("", SearchTokens.normTag("abcdefghijklmnopqrstuvwxyz0")); // 27 chars
    }

    @Test public void parseTagInputDedupesAndCaps() {
        assertEquals(Arrays.asList("новости", "музыка"),
                SearchTokens.parseTagInput("#Новости, музыка #новости"));
        List<String> many = SearchTokens.parseTagInput("a b c d e f g h i j");
        assertEquals(8, many.size());
        assertEquals(Collections.emptyList(), SearchTokens.parseTagInput(""));
        assertEquals(Collections.emptyList(), SearchTokens.parseTagInput(null));
    }

    @Test public void joinAndDisplayForms() {
        List<String> tags = Arrays.asList("news", "музыка");
        assertEquals("news, музыка", SearchTokens.joinTags(tags));
        assertEquals("#news #музыка", SearchTokens.displayTags(tags));
        assertEquals("", SearchTokens.joinTags(null));
    }

    @Test public void tokenizeSplitsTagsMentionsAndText() {
        assertEquals(Arrays.asList("#news", "bob", "hello"),
                SearchTokens.tokenize("#News @Bob hello,"));
        assertEquals(Arrays.asList("#нов"), SearchTokens.tokenize("  #Нов "));
        assertEquals(Collections.emptyList(), SearchTokens.tokenize("#"));
        assertEquals(Collections.emptyList(), SearchTokens.tokenize("   "));
        assertEquals(Collections.emptyList(), SearchTokens.tokenize(null));
    }

    @Test public void extractHashtagsFromText() {
        assertEquals(Arrays.asList("спорт", "музыка"),
                SearchTokens.extractHashtags("Новости #Спорт и #музыка!"));
        assertEquals(Collections.emptyList(), SearchTokens.extractHashtags("без тегов"));
    }

    @Test public void withExtractedMergesStoredAndTextTags() {
        List<String> tags = SearchTokens.withExtracted(
                Arrays.asList("news"), "пост про #Спорт");
        assertEquals(Arrays.asList("news", "спорт"), tags);
    }

    @Test public void scoreWeightsNameAboveTagAboveDescription() {
        List<String> tags = Arrays.asList("новости");
        int byName = SearchTokens.score("echo", "Echo Bot", "echo_bot", tags, "про музыку");
        int byTag = SearchTokens.score("новости", "Radio", "radio", tags, "про музыку");
        int byDesc = SearchTokens.score("музыку", "Radio", "radio", tags, "про музыку каждый день");
        assertTrue(byName > byTag);
        assertTrue(byTag > byDesc);
        assertTrue(byDesc > 0);
    }

    @Test public void tagTokenIsStrictFilterWithPrefixWhileTyping() {
        List<String> tags = Arrays.asList("новости", "музыка");
        // Exact and prefix (still typing) both match; exact scores higher.
        assertEquals(50, SearchTokens.score("#новости", "Radio", "radio", tags, ""));
        assertEquals(35, SearchTokens.score("#нов", "Radio", "radio", tags, ""));
        // Unknown tag filters everything out, even if the name would match.
        assertEquals(-1, SearchTokens.score("#спорт", "Radio", "radio", tags, "спорт"));
    }

    @Test public void multiTokenQueryUsesAndSemantics() {
        List<String> tags = Arrays.asList("updates");
        assertTrue(SearchTokens.score("hydra updates", "Hydra", "hydra", tags, "новости")
                > 0);
        // Second token matches nothing -> whole query fails (previously the
        // literal phrase "hydra updates" had to appear verbatim).
        assertEquals(-1, SearchTokens.score("hydra missing", "Hydra Updates Bot", "hydra", tags, ""));
        assertTrue(SearchTokens.matches("@hydra", "Hydra", "hydra_bot", tags, ""));
    }

    @Test public void emptyQueryMatchesEverything() {
        assertEquals(0, SearchTokens.score("", "Anything", "any", null, ""));
        assertEquals(0, SearchTokens.score(null, "Anything", "any", null, ""));
        assertTrue(SearchTokens.matches("  ", "Anything", "any", null, ""));
    }

    @Test public void yoFoldingAppliesToSearch() {
        assertTrue(SearchTokens.score("елка", "Ёлка FM", "elka", null, "") > 0);
        assertTrue(SearchTokens.score("#ёлка", "Radio", "radio",
                Arrays.asList("елка"), "") > 0);
    }

    @Test public void unknownTokenNeverMatches() {
        assertFalse(SearchTokens.matches("zzzqqq", "Hydra", "hydra", null, "desc"));
    }
}
