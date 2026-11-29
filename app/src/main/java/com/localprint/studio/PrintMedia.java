package com.localprint.studio;

/** Physical sheet sizes in hundredths of a millimetre, as used by IPP and PWG Raster. */
enum PrintMedia {
    A4("iso_a4_210x297mm", 21000, 29700, false),
    LETTER("na_letter_8.5x11in", 21590, 27940, false),
    A5("iso_a5_148x210mm", 14800, 21000, false),
    PHOTO_4X6("na_index-4x6_4x6in", 10160, 15240, true),
    A4_PHOTO("iso_a4_210x297mm", 21000, 29700, true),
    PHOTO_5X7("na_5x7_5x7in", 12700, 17780, true);

    final String keyword;
    final int width;
    final int height;
    final boolean photo;

    PrintMedia(String keyword, int width, int height, boolean photo) {
        this.keyword = keyword;
        this.width = width;
        this.height = height;
        this.photo = photo;
    }

    int pixelsWide(int dpi) { return width * dpi / 2540; }
    int pixelsHigh(int dpi) { return height * dpi / 2540; }
    double pointsWide() { return width * 72.0 / 2540; }
    double pointsHigh() { return height * 72.0 / 2540; }
}
