package io.github.inify.gallerylivelens;

interface ILiveLensService {
    String analyzeImage(in byte[] jpegBytes, int screenWidth, int screenHeight, int imgWidth, int imgHeight);
    String getConfigJson();
}
