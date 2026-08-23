package dev.nadir.opsrag.ingest;

import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.node.BlockQuote;
import org.commonmark.node.BulletList;
import org.commonmark.node.Code;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Image;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.OrderedList;
import org.commonmark.node.Paragraph;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.Text;

/**
 * Extracts plain prose from a CommonMark node.
 *
 * <p>CommonMark ships {@code TextContentRenderer}, but its output is shaped for display
 * rather than embedding: inline code becomes {@code "CrashLoopBackOff"} with literal
 * quote characters, and a link becomes {@code "phase" (#pod-phase)} with the target
 * appended. Across a corpus with 4,837 fenced blocks and links on most pages, that is a
 * large amount of punctuation and URL fragments embedded as if it were meaning.
 *
 * <p>So text is extracted directly instead:
 * <ul>
 *   <li>inline code contributes its literal content, unquoted — this is what keeps
 *       {@code SQLSTATE 23505} and {@code CrashLoopBackOff} intact as searchable
 *       tokens, which the lexical half of retrieval depends on;</li>
 *   <li>links contribute their label only, never their target;</li>
 *   <li>images contribute nothing — alt text is rarely answerable content;</li>
 *   <li>lists and tables keep row and item structure, since flattening a table into one
 *       line destroys the association between a cell and its row.</li>
 * </ul>
 */
final class TextExtractor {

    private TextExtractor() {
    }

    static String extract(Node node) {
        StringBuilder out = new StringBuilder();
        append(node, out);
        return out.toString().strip();
    }

    private static void append(Node node, StringBuilder out) {
        switch (node) {
            case Text text -> out.append(text.getLiteral());
            case Code code -> out.append(code.getLiteral());
            case SoftLineBreak ignored -> out.append(' ');
            case HardLineBreak ignored -> out.append('\n');

            // Alt text is usually a filename or a repeat of the caption.
            case Image ignored -> {
            }
            // Raw HTML carries markup, not prose.
            case HtmlInline ignored -> {
            }
            case HtmlBlock ignored -> {
            }

            case BulletList list -> appendListItems(list, out);
            case OrderedList list -> appendListItems(list, out);
            case ListItem item -> {
                appendChildren(item, out);
                trimTrailingSpaces(out);
            }

            case TableBlock table -> appendJoined(table, out, "\n");
            case TableRow row -> appendCells(row, out);
            case TableCell cell -> appendChildren(cell, out);

            case BlockQuote quote -> appendJoined(quote, out, "\n");
            case Paragraph paragraph -> appendChildren(paragraph, out);

            default -> appendChildren(node, out);
        }
    }

    private static void appendListItems(Node list, StringBuilder out) {
        for (Node item = list.getFirstChild(); item != null; item = item.getNext()) {
            out.append("- ");
            append(item, out);
            if (item.getNext() != null) {
                out.append('\n');
            }
        }
    }

    private static void appendCells(Node row, StringBuilder out) {
        for (Node cell = row.getFirstChild(); cell != null; cell = cell.getNext()) {
            append(cell, out);
            if (cell.getNext() != null) {
                out.append(" | ");
            }
        }
    }

    private static void appendJoined(Node parent, StringBuilder out, String separator) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
            append(child, out);
            if (child.getNext() != null) {
                out.append(separator);
            }
        }
    }

    private static void appendChildren(Node parent, StringBuilder out) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
            append(child, out);
        }
    }

    private static void trimTrailingSpaces(StringBuilder out) {
        while (!out.isEmpty() && out.charAt(out.length() - 1) == ' ') {
            out.setLength(out.length() - 1);
        }
    }
}
