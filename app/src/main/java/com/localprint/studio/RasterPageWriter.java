package com.localprint.studio;

import java.io.IOException;

/** Streams each rendered page as top-to-bottom strips of opaque sRGB pixels. */
interface RasterPageWriter {
    void beginPage() throws IOException;
    void writeBand(int[] pixels, int rows) throws IOException;
    void endPage() throws IOException;
    void finish() throws IOException;
}
