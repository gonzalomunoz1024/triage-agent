package com.triage.agent.workspace.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class TextEditTest {

    private static final String BANNER = """
            export function Banner() {
              return (
                <div className="banner">
                  <span>Checkout</span>
                </div>
              )
            }
            """;

    @Test
    void replacesTheOnePlaceAndSaysWhichLineItWas() {
        TextEdit.Applied applied = new TextEdit("      <span>Checkout</span>", "      <span>Checkout</span>\n      <small>v2</small>", false)
                .applyTo(BANNER, "Banner.tsx");

        assertThat(applied.text()).contains("<span>Checkout</span>\n      <small>v2</small>\n    </div>");
        assertThat(applied.replacements()).isEqualTo(1);
        assertThat(applied.line()).isEqualTo(4);
        assertThat(applied.before()).isEqualTo("      <span>Checkout</span>");
        assertThat(applied.after()).isEqualTo("      <span>Checkout</span>\n      <small>v2</small>");
    }

    @Test
    void showsTheWholeLinesAChangeTouched() {
        TextEdit.Applied word = new TextEdit("Checkout", "Cart", false).applyTo(BANNER, "Banner.tsx");
        assertThat(word.before()).isEqualTo("      <span>Checkout</span>");
        assertThat(word.after()).isEqualTo("      <span>Cart</span>");

        // a piece that runs from the middle of one line into the next
        TextEdit.Applied across = new TextEdit("\"banner\">\n      <span>", "\"banner\"><span>", false).applyTo(BANNER, "Banner.tsx");
        assertThat(across.line()).isEqualTo(3);
        assertThat(across.before()).isEqualTo("    <div className=\"banner\">\n      <span>Checkout</span>");
        assertThat(across.after()).isEqualTo("    <div className=\"banner\"><span>Checkout</span>");

        TextEdit.Applied gone = new TextEdit("      <span>Checkout</span>\n", "", false).applyTo(BANNER, "Banner.tsx");
        assertThat(gone.before()).isEqualTo("      <span>Checkout</span>");
        assertThat(gone.after()).isEmpty();

        TextEdit.Applied partGone = new TextEdit("<span>Checkout</span>", "", false).applyTo(BANNER, "Banner.tsx");
        assertThat(partGone.after()).isEqualTo("      ");
    }

    @Test
    void anEmptyNewTextTakesThePieceOut() {
        TextEdit.Applied applied = new TextEdit("      <span>Checkout</span>\n", null, false).applyTo(BANNER, "Banner.tsx");

        assertThat(applied.text()).doesNotContain("span").contains("<div className=\"banner\">\n    </div>");
    }

    @Test
    void aPieceThatIsThereTwiceIsRefusedUnlessEveryPlaceIsWanted() {
        String text = "a = 1\nb = 1\n";

        assertThatThrownBy(() -> new TextEdit("= 1", "= 2", false).applyTo(text, "x.py"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("old_string occurs 2 times in x.py. Add the lines around it so that it is there only once, "
                        + "or set replace_all to true.");

        TextEdit.Applied applied = new TextEdit("= 1", "= 2", true).applyTo(text, "x.py");
        assertThat(applied.text()).isEqualTo("a = 2\nb = 2\n");
        assertThat(applied.replacements()).isEqualTo(2);
        assertThat(applied.line()).isEqualTo(1);
    }

    @Test
    void aMissSaysWhereTheFirstLineIsWhenOnlyTheSpacesDiffer() {
        assertThatThrownBy(() -> new TextEdit("<span>Checkout</span>\n</div>", "x", false).applyTo(BANNER, "Banner.tsx"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("old_string was not found in Banner.tsx. Its first line is at line 4, so the "
                        + "indentation or a later line differs. Read the file again with read_file");

        assertThatThrownBy(() -> new TextEdit("<span>Cart</span>", "x", false).applyTo(BANNER, "Banner.tsx"))
                .hasMessageStartingWith("old_string was not found in Banner.tsx. Read the file again with read_file");
    }

    @Test
    void refusesAChangeThatChangesNothingOrNamesNothing() {
        assertThatThrownBy(() -> new TextEdit("banner", "banner", false).applyTo(BANNER, "Banner.tsx"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("are the same");
        assertThatThrownBy(() -> new TextEdit("", "x", false).applyTo(BANNER, "Banner.tsx"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("old_string is empty");
        assertThatThrownBy(() -> new TextEdit(null, "x", false).applyTo(BANNER, "Banner.tsx"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("old_string is empty");
    }

    @Test
    void keepsWindowsLineEndsWhenTheModelWrotePlainOnes() {
        String text = "first\r\nsecond\r\nthird\r\n";

        TextEdit.Applied applied = new TextEdit("first\nsecond", "first\nnew\nsecond", false).applyTo(text, "notes.txt");

        assertThat(applied.text()).isEqualTo("first\r\nnew\r\nsecond\r\nthird\r\n");
    }
}
