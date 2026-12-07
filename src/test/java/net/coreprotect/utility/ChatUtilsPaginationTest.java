package net.coreprotect.utility;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import net.coreprotect.language.Language;
import net.coreprotect.language.Phrase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ChatUtilsPaginationTest {
    private String originalLookupPage;

    @BeforeEach
    void setUp() {
        originalLookupPage = Language.getTranslatedPhrase(Phrase.LOOKUP_PAGE);
        Language.setTranslatedPhrase(Phrase.LOOKUP_PAGE, "第 {0} 页");
    }

    @AfterEach
    void tearDown() {
        if (originalLookupPage != null) {
            Language.setTranslatedPhrase(Phrase.LOOKUP_PAGE, originalLookupPage);
        }
    }

    @Test
    void buildPageNumbersCoversAllRangesAndInvariants() {
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7), ChatUtils.buildPageNumbers(3, 7));
        assertEquals(List.of(1, 2, 3, 252, 501), ChatUtils.buildPageNumbers(1, 501));
        assertEquals(List.of(1, 2, 3, 4, 252, 501), ChatUtils.buildPageNumbers(3, 501));
        assertEquals(List.of(1, 125, 249, 250, 251, 376, 501), ChatUtils.buildPageNumbers(250, 501));
        assertEquals(List.of(1, 249, 498, 499, 500, 501), ChatUtils.buildPageNumbers(499, 501));
        assertEquals(List.of(1, 250, 499, 500, 501), ChatUtils.buildPageNumbers(501, 501));
        assertEquals(List.of(1, 2, 3, 4, 5, 12, 20), ChatUtils.buildPageNumbers(4, 20));
        assertEquals(List.of(1, 1250, 2500, 3750, 5001), ChatUtils.buildPageNumbers(2500, 5001));
        assertEquals(ChatUtils.buildPageNumbers(1, 501), ChatUtils.buildPageNumbers(0, 501));
        assertEquals(ChatUtils.buildPageNumbers(501, 501), ChatUtils.buildPageNumbers(999, 501));
        for (int total = 2; total <= 30; total++) {
            for (int page = 1; page <= total; page++) {
                List<Integer> pages = ChatUtils.buildPageNumbers(page, total);
                assertEquals(1, pages.get(0));
                assertEquals(total, pages.get(pages.size() - 1));
                assertTrue(pages.contains(page));
                for (int i = 0; i + 1 < pages.size(); i++) {
                    int diff = pages.get(i + 1) - pages.get(i);
                    assertTrue(diff == 1 || diff >= 3, "Invalid gap " + diff + " in " + pages);
                }
            }
        }
    }

    @Test
    void getPageNavigationFormatsSeparatorsLinksAndCurrentPage() {
        assertEquals("第 1/1 页 ", Chat.toPlainText(ChatUtils.getPageNavigation("hp", 1, 1, false)));
        String page3of7 = ChatUtils.getPageNavigation("hp", 3, 7, false);
        assertEquals("◀ 第 3/7 页 ▶ (1 | 2 | 3 | 4 | 5 | 6 | 7)", Chat.toPlainText(page3of7));
        assertTrue(page3of7.contains(Color.WHITE + Color.UNDERLINE + "3" + Color.RESET + " "));
        assertFalse(page3of7.contains("|/hp l 3|"));
        assertTrue(page3of7.contains("|/hp l 7|7" + Chat.COMPONENT_TAG_CLOSE));
        String mid250 = ChatUtils.getPageNavigation("hp", 250, 501, true);
        assertEquals("◀ 第 250/501+ 页 ▶ (1 ... 125 ... 249 | 250 | 251 ... 376 ... 501)", Chat.toPlainText(mid250));
        assertTrue(mid250.contains(Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_SUGGEST + "|/hp l |"));
        assertTrue(mid250.contains("|/hp l 125|125 ") && mid250.contains("|/hp l 376|376 "));
        assertEquals("◀ 第 501/501+ 页 (1 ... 250 ... 499 | 500 | 501)", Chat.toPlainText(ChatUtils.getPageNavigation("hp", 501, 501, true)));
        assertEquals("◀ 第 2500/5001+ 页 ▶ (1 ... 1250 ... 2500 ... 3750 ... 5001)", Chat.toPlainText(ChatUtils.getPageNavigation("hp", 2500, 5001, true)));
    }
}
