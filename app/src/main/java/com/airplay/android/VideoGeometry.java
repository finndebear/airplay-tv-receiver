package com.airplay.android;

/** Fits the entire source picture inside the screen without cropping or distortion. */
final class VideoGeometry {
    static int[] fit(int sourceWidth, int sourceHeight, int screenWidth, int screenHeight) {
        if (sourceWidth <= 0 || sourceHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) {
            throw new IllegalArgumentException("Dimensions must be positive");
        }
        if ((long) sourceWidth * screenHeight > (long) screenWidth * sourceHeight) {
            return new int[]{screenWidth, Math.max(1, (int) Math.round((double) screenWidth * sourceHeight / sourceWidth))};
        }
        return new int[]{Math.max(1, (int) Math.round((double) screenHeight * sourceWidth / sourceHeight)), screenHeight};
    }
}
