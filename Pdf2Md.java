///usr/bin/env jbang "$0" "$@" ; exit $?

// https://central.sonatype.com/artifact/commons-io/commons-io/versions
//DEPS commons-io:commons-io:2.22.0

// https://central.sonatype.com/artifact/org.apache.pdfbox/pdfbox/versions
//DEPS org.apache.pdfbox:pdfbox:3.0.8

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.font.PDFontDescriptor;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

public class Pdf2Md {

    private final PrintStream SYSOUT = System.out;
    private final PrintStream SYSERR = System.err;
    private boolean alwaysNext = false;
    private boolean debug = true;
    private int startPage = 1;
    private int endPage = Integer.MAX_VALUE;
    private File infile;
    private File outfile;
    private boolean append = false;
    private String encoding = "UTF-8";
    private String password = "";
    private boolean rotationMagic = false;
    private boolean sort = false;
    private boolean ignoreBeads = false;

    public static void main( String[] args ) {
        // suppress the Dock icon on OS X
        System.setProperty("apple.awt.UIElement", "true");

        var callable = new Pdf2Md();
        callable.infile = new File(args[0]);
        callable.outfile = new File(args[1]);
        int exitCode = callable.call();
        System.exit(exitCode);
    }

    public Integer call() {
        String ext = ".md";
        try (PDDocument document = Loader.loadPDF(infile);
             Writer output = createOutputWriter()) {

            long startTime = startProcessing("Loading PDF " + infile);
            AccessPermission ap = document.getCurrentAccessPermission();
            if (!ap.canExtractContent()) {
                SYSERR.println( "You do not have permission to extract text");
                return 1;
            }
            stopProcessing("Time for loading: ", startTime);

            startTime = startProcessing("Starting text extraction");
            if (debug) {
                SYSERR.println("Writing to " + outfile.getAbsolutePath());
            }

            PDFTextStripper stripper;
            if (rotationMagic) {
                stripper = new FilteredText2Markdown();
            } else {
                stripper = new PDFText2Markdown();
            }
            stripper.setSortByPosition(sort);
            stripper.setShouldSeparateByBeads(!ignoreBeads);

            // Extract text for main document:
            extractPages(startPage, Math.min(endPage, document.getNumberOfPages()),
                    stripper, document, output, rotationMagic, alwaysNext);
        } catch (IOException ioe) {
            System.err.println("Error extracting text for document [" + ioe.getClass().getSimpleName() + "]: " + ioe.getMessage());
            return 4;
        }
        return 0;
    }

    private void extractPages(int startPage, int endPage, PDFTextStripper stripper, PDDocument document, Writer output,
                              boolean rotationMagic, boolean alwaysNext) throws IOException {
        for (int p = startPage; p <= endPage; ++p) {
            stripper.setStartPage(p);
            stripper.setEndPage(p);
            try {
                if (rotationMagic) {
                    PDPage page = document.getPage(p - 1);
                    int rotation = page.getRotation();
                    page.setRotation(0);
                    AngleCollector angleCollector = new AngleCollector();
                    angleCollector.setStartPage(p);
                    angleCollector.setEndPage(p);
                    angleCollector.writeText(document, new NullWriter());
                    // rotation magic
                    for (int angle : angleCollector.getAngles())
                    {
                        // prepend a transformation
                        // (we could skip these parts for angle 0, but it doesn't matter much)
                        try (org.apache.pdfbox.pdmodel.PDPageContentStream cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(document, page,
                                org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode.PREPEND, false)) {
                            cs.transform(Matrix.getRotateInstance(-Math.toRadians(angle), 0, 0));
                        }

                        stripper.writeText(document, output);

                        // remove prepended transformation
                        page.getCOSObject().getCOSArray(COSName.CONTENTS).remove(0);
                    }
                    page.setRotation(rotation);
                } else {
                    stripper.writeText(document, output);
                }
            } catch (IOException ex) {
                if (!alwaysNext) {
                    throw ex;
                }
                System.err.println("Failed to process page " + p + " " + ex.getMessage());
            }
        }
    }

    private Writer createOutputWriter() throws IOException {
        return new OutputStreamWriter(new FileOutputStream(outfile, append), encoding);
    }

    private long startProcessing(String message) {
        if (debug) {
            SYSERR.println(message);
        }
        return System.currentTimeMillis();
    }

    private void stopProcessing(String message, long startTime) {
        if (debug) {
            long stopTime = System.currentTimeMillis();
            float elapsedTime = ((float)(stopTime - startTime)) / 1000;
            SYSERR.println(message + elapsedTime + " seconds");
        }
    }

    static int getAngle(TextPosition text) {
        // should this become a part of TextPosition?
        Matrix m = text.getTextMatrix().clone();
        m.concatenate(text.getFont().getFontMatrix());
        return (int) Math.round(Math.toDegrees(Math.atan2(m.getShearY(), m.getScaleY())));
    }
}

/**
 * PDFText2Markdown that only processes glyphs that have angle 0.
 */
class FilteredText2Markdown extends PDFText2Markdown {
    @Override
    protected void processTextPosition(org.apache.pdfbox.text.TextPosition text) {
        int angle = Pdf2Md.getAngle(text);
        if (angle == 0) {
            super.processTextPosition(text);
        }
    }
}

class PDFText2Markdown extends PDFTextStripper {
    private final FontState fontState = new FontState();

    /** Constructor. */
    public PDFText2Markdown() {
        setLineSeparator(LINE_SEPARATOR);
        setParagraphStart(LINE_SEPARATOR);
        setParagraphEnd(LINE_SEPARATOR);
        setPageStart(LINE_SEPARATOR);
        setPageEnd(LINE_SEPARATOR);
        setArticleStart(LINE_SEPARATOR);
        setArticleEnd(LINE_SEPARATOR);
    }

    /**
     * Escape some Markdown characters.
     *
     * @param chars String to be escaped
     * @return returns escaped String.
     */
    private static String escape(String chars) {
        StringBuilder builder = new StringBuilder(chars.length());
        for (int i = 0; i < chars.length(); i++) {
            appendEscaped(builder, chars.charAt(i));
        }
        return builder.toString();
    }

    private static void appendEscaped(StringBuilder builder, char character) {
        switch (character) {
            case '*':
            case '+':
            case '-':
            case '#':
            case '\\':
            case '`':
            case '[':
            case ']':
            case '(':
            case ')':
            case '!':
            case '_':
                builder.append('\\').append(character);
                break;
            // Escape HTML special characters in inline HTML
            case '<':
                builder.append("&lt;");
                break;
            case '>':
                builder.append("&gt;");
                break;
            case '&':
                builder.append("&amp;");
                break;
            case 178:
                builder.append("<sup>2</sup>");
                break;
            case 179:
                builder.append("<sup>3</sup>");
                break;
            default:
                builder.append(character);
                break;
        }
    }

    /**
     * Write out the article separator with proper text direction information.
     *
     * @param isLTR true if direction of text is left to right
     * @throws IOException If there is an error writing to the stream.
     */
    @Override
    protected void startArticle(boolean isLTR) throws IOException {
        super.writeString(LINE_SEPARATOR);
    }

    /**
     * Write out the article separator.
     *
     * @throws IOException If there is an error writing to the stream.
     */
    @Override
    protected void endArticle() throws IOException {
        super.endArticle();
        super.writeString(LINE_SEPARATOR);
    }

    /**
     * Write a string to the output stream, maintain font state, and escape some Markdown
     * characters. The font state is only preserved per word.
     *
     * @param text The text to write to the stream.
     * @param textPositions The corresponding text positions.
     * @throws IOException If there is an error writing to the stream.
     */
    @Override
    protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
        super.writeString(fontState.push(text, textPositions));
    }

    /**
     * Write a string to the output stream and escape some Markdown characters.
     *
     * @param chars String to be written to the stream.
     * @throws IOException If there is an error writing to the stream.
     */
    @Override
    protected void writeString(String chars) throws IOException {
        super.writeString(escape(chars));
    }

    /**
     * Writes the Markdown paragraph end to the output. Furthermore, it will also clear the font
     * state.
     * <p>
     * {@inheritDoc}
     */
    @Override
    protected void writeParagraphEnd() throws IOException {
        // do not escape HTML
        super.writeString(fontState.clear());

        super.writeParagraphEnd();
    }

    /**
     * A helper class to maintain the current font state. Its public methods will emit opening and
     * closing tags as needed and in the correct order.
     * <p>
     * Responsible for applying Markdown formatting based on font properties. Supports bold and
     * italic text based on font descriptors.
     *
     * @author Axel Dörfler
     * @author Saurav Rawat
     */
    private static class FontState {
        private final List<String> stateList = new ArrayList<>();
        private final Set<String> stateSet = new HashSet<>();

        /**
         * Pushes new {@link TextPosition TextPositions} into the font state. The state is only
         * preserved correctly for each letter if the number of letters in <code>text</code> matches
         * the number of {@link TextPosition} objects. Otherwise, it's done once for the complete
         * array (just by looking at its first entry).
         *
         * @return A string that contains the text including tag changes caused by its font state.
         */
        public String push(String text, List<TextPosition> textPositions) {
            StringBuilder buffer = new StringBuilder();

            if (text.length() == textPositions.size()) {
                // There is a 1:1 mapping, and we can use the TextPositions directly
                for (int i = 0; i < text.length(); i++) {
                    push(buffer, text.charAt(i), textPositions.get(i));
                }
            } else if (!text.isEmpty()) {
                // The normalized text does not match the number of TextPositions, so we'll just
                // have a look at its first entry.
                // TODO change PDFTextStripper.normalize() such that it maintains the 1:1 relation
                if (textPositions.isEmpty()) {
                    return text;
                }
                push(buffer, text.charAt(0), textPositions.get(0));
                buffer.append(escape(text.substring(1)));
            }
            return buffer.toString();
        }

        /**
         * Closes all open Markdown formatting.
         *
         * @return A string that contains the closing tags of all currently open Markdown
         * formatting.
         */
        public String clear() {
            StringBuilder buffer = new StringBuilder();
            closeUntil(buffer, null);
            stateList.clear();
            stateSet.clear();
            return buffer.toString();
        }

        protected String push(StringBuilder buffer, char character, TextPosition textPosition) {
            boolean bold = false;
            boolean italics = false;

            PDFontDescriptor descriptor = textPosition.getFont().getFontDescriptor();
            if (descriptor != null) {
                bold = isBold(descriptor);
                italics = isItalic(descriptor);
            }

            buffer.append(bold ? open("**") : close("**"));
            buffer.append(italics ? open("*") : close("*"));

            appendEscaped(buffer, character);

            return buffer.toString();
        }

        private String open(String tag) {
            if (stateSet.contains(tag)) {
                return "";
            }
            stateList.add(tag);
            stateSet.add(tag);

            return openTag(tag);
        }

        private String close(String tag) {
            if (!stateSet.contains(tag)) {
                return "";
            }
            // Close all tags until (but including) the one we should close
            StringBuilder tagsBuilder = new StringBuilder();
            int index = closeUntil(tagsBuilder, tag);

            // Remove from state
            stateList.remove(index);
            stateSet.remove(tag);

            // Now open the states that were closed but should remain open again
            for (; index < stateList.size(); index++) {
                tagsBuilder.append(openTag(stateList.get(index)));
            }
            return tagsBuilder.toString();
        }

        private int closeUntil(StringBuilder tagsBuilder, String endTag) {
            for (int i = stateList.size(); i-- > 0;) {
                String tag = stateList.get(i);
                tagsBuilder.append(closeTag(tag));
                if (tag.equals(endTag)) {
                    return i;
                }
            }
            return -1;
        }

        private String openTag(String tag) {
            return tag;
        }

        private String closeTag(String tag) {
            return tag;
        }

        private boolean isBold(PDFontDescriptor descriptor) {
            if (descriptor.isForceBold()) {
                return true;
            }
            return descriptor.getFontName().toLowerCase().contains("bold");
        }

        private boolean isItalic(PDFontDescriptor descriptor) {
            if (descriptor.isItalic()) {
                return true;
            }
            String fontName = descriptor.getFontName().toLowerCase();
            return fontName.contains("italic") || fontName.contains("oblique");
        }
    }
}

/**
 * Collect all angles while doing text extraction. Angles are in degrees and rounded to the closest
 * integer (to avoid slight differences from floating point arithmetic resulting in similarly
 * angled glyphs being treated separately). This class must be constructed for each page so that the
 * angle set is initialized.
 */
class AngleCollector extends PDFTextStripper {
    private final Set<Integer> angles = new TreeSet<>();

    AngleCollector() throws IOException {
    }

    Set<Integer> getAngles() {
        return angles;
    }

    @Override
    protected void processTextPosition(TextPosition text) {
        int angle = Pdf2Md.getAngle(text);
        angle = (angle + 360) % 360;
        angles.add(angle);
    }
}

/**
 * Dummy output.
 */
class NullWriter extends Writer {
    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        // do nothing
    }

    @Override
    public void flush() throws IOException {
        // do nothing
    }

    @Override
    public void close() throws IOException {
        // do nothing
    }
}
