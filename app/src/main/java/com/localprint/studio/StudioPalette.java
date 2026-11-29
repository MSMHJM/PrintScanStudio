package com.localprint.studio;

/** Semantic colors shared by the native device, print and scan screens. */
final class StudioPalette {
    private static final StudioPalette LIGHT = new StudioPalette(false);
    private static final StudioPalette DARK = new StudioPalette(true);

    final int ink;
    final int muted;
    final int accent;
    final int tint;
    final int bg;
    final int edge;
    final int surface;
    final int primaryText;
    final int ripple;
    final int disabledPrimaryText;
    final int disabledSecondaryText;

    final int heroStart;
    final int heroEnd;
    final int heroText;
    final int heroMuted;
    final int heroTint;

    final int success;
    final int successTint;
    final int warning;
    final int warningTint;
    final int error;
    final int errorTint;

    // Existing screen code can adopt the semantic names incrementally.
    final int green;
    final int white;

    // The print preview represents physical paper in either app theme.
    final int previewPaper = 0xffffffff;
    final int cropOutline = 0xff214dc8;
    final int cropShade = 0x99182749;

    static StudioPalette of(boolean dark) {
        return dark ? DARK : LIGHT;
    }

    private StudioPalette(boolean dark) {
        if (dark) {
            ink = 0xffedf2ff;
            muted = 0xffabb7d1;
            accent = 0xff9db6ff;
            tint = 0xff233252;
            bg = 0xff0e1423;
            edge = 0xff364564;
            surface = 0xff171f32;
            primaryText = 0xff10224f;
            ripple = 0x3884a5ff;
            disabledPrimaryText = 0xff4a5e94;
            disabledSecondaryText = 0xff8b98b6;

            heroStart = 0xff172a55;
            heroEnd = 0xff203e8a;
            heroText = 0xffffffff;
            heroMuted = 0xffd9e4ff;
            heroTint = 0x1cffffff;

            success = 0xff80dcb5;
            successTint = 0xff163a34;
            warning = 0xffffcd8b;
            warningTint = 0xff3d2d22;
            error = 0xffffb4b0;
            errorTint = 0xff432730;
        } else {
            ink = 0xff15213a;
            muted = 0xff53627c;
            accent = 0xff214dc8;
            tint = 0xffeaf0ff;
            bg = 0xfff7f9fd;
            edge = 0xffdce4f1;
            surface = 0xffffffff;
            primaryText = 0xffffffff;
            ripple = 0x30214dc8;
            disabledPrimaryText = 0xffcad6fa;
            disabledSecondaryText = 0xff6d7a96;

            heroStart = 0xff16389c;
            heroEnd = 0xff214dc8;
            heroText = 0xffffffff;
            heroMuted = 0xffe0e9ff;
            heroTint = 0x1fffffff;

            success = 0xff116048;
            successTint = 0xffe8f6ee;
            warning = 0xff83500e;
            warningTint = 0xfffff2da;
            error = 0xffa12634;
            errorTint = 0xffffeef0;
        }
        green = accent;
        white = surface;
    }
}
