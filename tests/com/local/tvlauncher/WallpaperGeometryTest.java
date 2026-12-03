package com.local.tvlauncher;

/** Plain JVM regression checks for very wide or tall photos on a TV. */
public final class WallpaperGeometryTest {
    private static void check(int width, int height, int sw, int sh, int sample, int fallbackSample,
                              int cropWidth, int cropHeight) {
        int actual = Wallpaper.screenSample(width, height, sw, sh);
        int bounded = Wallpaper.boundedSample(width, height, sw, sh, actual);
        float scale = Math.max(sw / (float) width, sh / (float) height);
        if (sample != actual || fallbackSample != bounded
                || cropWidth != Wallpaper.cropSize(width, sw, scale)
                || cropHeight != Wallpaper.cropSize(height, sh, scale)) {
            throw new AssertionError("Unexpected decode geometry for " + width + "x" + height);
        }
    }

    public static void main(String[] args) {
        check(32000, 900, 1920, 1080, 1, 16, 1600, 900);
        check(24000, 1200, 1920, 1080, 1, 8, 2133, 1200);
        check(900, 32000, 1920, 1080, 1, 16, 900, 506);
        check(4000, 3000, 1920, 1080, 2, 2, 4000, 2250);
        check(1280, 720, 1920, 1080, 1, 1, 1280, 720);
        check(1, 32000, 1920, 1080, 1, 16, 1, 1);
        check(Integer.MAX_VALUE, 1, 1, 1, 1, 1 << 30, 1, 1);
        check(Integer.MAX_VALUE, Integer.MAX_VALUE, 1, 1, 1 << 30, 1 << 30,
                Integer.MAX_VALUE, Integer.MAX_VALUE);
        System.out.println("8 wallpaper geometry checks passed");
    }
}
