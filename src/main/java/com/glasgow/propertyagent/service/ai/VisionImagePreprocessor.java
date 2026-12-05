package com.glasgow.propertyagent.service.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * REF-02 / IMP-03 / UPG-01: Single-responsibility image preprocessor for multimodal Vision LLMs.
 *  - Sniffs magic bytes (WEBP/PNG/JPEG/GIF) instead of trusting file extensions
 *  - Applies JPEG EXIF orientation transforms so rotated phone photos stay upright
 *  - Guards image dimensions against OOM bombs before full decode
 *  - Encodes architectural floorplans as lossless high-contrast RGB PNG (for .png/.webp) or high-quality JPEG
 *  - Encodes property gallery photos as compressed RGB JPEG and returns null if corrupt/undecodable
 */
public final class VisionImagePreprocessor {

    private static final Logger log = LoggerFactory.getLogger(VisionImagePreprocessor.class);
    private static final int MAX_IMAGE_DIM = 16_000;
    private static final long MAX_IMAGE_PIXELS = 64_000_000L;

    public enum DetectedFormat {
        JPEG, PNG, WEBP, GIF, UNKNOWN
    }

    private VisionImagePreprocessor() {}

    public static List<Path> filterInformativePhotos(List<Path> photos, int maxCap) {
        if (photos == null || photos.isEmpty()) return List.of();
        List<Path> filtered = new ArrayList<>();
        Set<String> seenDigests = new HashSet<>();
        byte[] buffer = new byte[8192];

        for (Path p : photos) {
            if (p == null) continue;
            String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.contains("epc") || name.contains("logo") || name.contains("icon")
                    || name.contains("energy") || name.contains("qr") || name.contains("badge")
                    || name.contains("-thumb.") || name.contains("streetview")) {
                continue;
            }
            try {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                long size = Files.size(p);
                if (size < 4000) {
                    continue;
                }
                DetectedFormat fmt = detectImageFormat(p);
                if (fmt == DetectedFormat.UNKNOWN) {
                    continue;
                }
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream in = Files.newInputStream(p)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        md.update(buffer, 0, read);
                    }
                }
                String digest = HexFormat.of().formatHex(md.digest());
                if (!seenDigests.add(digest)) {
                    continue;
                }
            } catch (Exception e) {
                log.debug("Skipping unreadable photo '{}': {}", p, e.getMessage());
                continue;
            }
            filtered.add(p);
            if (maxCap > 0 && filtered.size() >= maxCap) {
                break;
            }
        }
        return filtered;
    }

    public static DetectedFormat detectImageFormat(Path imageFile) {
        if (imageFile == null) return DetectedFormat.UNKNOWN;
        byte[] header = new byte[12];
        int totalRead = 0;
        try (InputStream in = Files.newInputStream(imageFile)) {
            while (totalRead < header.length) {
                int r = in.read(header, totalRead, header.length - totalRead);
                if (r < 0) break;
                totalRead += r;
            }
        } catch (Exception e) {
            return DetectedFormat.UNKNOWN;
        }
        if (totalRead >= 12
                && header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                && header[8] == 'W' && header[9] == 'E' && header[10] == 'B' && header[11] == 'P') {
            return DetectedFormat.WEBP;
        }
        if (totalRead >= 8
                && (header[0] & 0xFF) == 0x89 && header[1] == 'P' && header[2] == 'N' && header[3] == 'G'
                && (header[4] & 0xFF) == 0x0D && (header[5] & 0xFF) == 0x0A
                && (header[6] & 0xFF) == 0x1A && (header[7] & 0xFF) == 0x0A) {
            return DetectedFormat.PNG;
        }
        if (totalRead >= 3
                && (header[0] & 0xFF) == 0xFF && (header[1] & 0xFF) == 0xD8 && (header[2] & 0xFF) == 0xFF) {
            return DetectedFormat.JPEG;
        }
        if (totalRead >= 6
                && header[0] == 'G' && header[1] == 'I' && header[2] == 'F'
                && header[3] == '8' && (header[4] == '7' || header[4] == '9') && header[5] == 'a') {
            return DetectedFormat.GIF;
        }
        return DetectedFormat.UNKNOWN;
    }

    public static byte[] prepareFloorplanBytesForVision(Path imageFile, int maxDimension) {
        BufferedImage original = null;
        BufferedImage oriented = null;
        BufferedImage canvas = null;
        try {
            long fileSize = Files.size(imageFile);
            if (fileSize < 20) return null;
            DetectedFormat format = detectImageFormat(imageFile);
            if (format == DetectedFormat.UNKNOWN) {
                log.debug("Rejected floorplan '{}' with unrecognized magic bytes", imageFile);
                return null;
            }
            boolean isWebp = format == DetectedFormat.WEBP;
            boolean isPng = format == DetectedFormat.PNG;
            int exifOrientation = format == DetectedFormat.JPEG ? readJpegExifOrientation(imageFile) : 1;

            // Zero-copy metadata check via ImageReader BEFORE full raster decode
            if (!isWebp && format != DetectedFormat.GIF && exifOrientation == 1 && fileSize < 600_000) {
                ImageMeta meta = probeImageMetadata(imageFile);
                if (meta != null && meta.valid() && !meta.hasAlpha()
                        && meta.width() <= maxDimension && meta.height() <= maxDimension) {
                    return Files.readAllBytes(imageFile);
                }
            }

            original = safeDecodeWithDimensionGuard(imageFile);
            if (original == null) {
                log.debug("Could not decode floorplan image '{}'; skipping.", imageFile);
                return null;
            }
            oriented = applyExifOrientation(original, exifOrientation);
            int width = oriented.getWidth();
            int height = oriented.getHeight();

            // Secondary zero-copy fast path if ImageTypeSpecifier lacked alpha metadata before decode
            if (!isWebp && format != DetectedFormat.GIF && !oriented.getColorModel().hasAlpha()
                    && exifOrientation == 1 && width <= maxDimension && height <= maxDimension
                    && fileSize < 600_000) {
                return Files.readAllBytes(imageFile);
            }

            double scale = Math.min(1.0, (double) maxDimension / Math.max(width, height));
            int newWidth = Math.max(1, (int) Math.round(width * scale));
            int newHeight = Math.max(1, (int) Math.round(height * scale));

            canvas = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2d = canvas.createGraphics();
            try {
                g2d.setColor(Color.WHITE);
                g2d.fillRect(0, 0, newWidth, newHeight);
                g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2d.drawImage(oriented, 0, 0, newWidth, newHeight, Color.WHITE, null);
            } finally {
                g2d.dispose();
            }

            // WebP and PNG floorplans output lossless PNG (preserves Phase 2/2.5 test assertions)
            if (isPng || isWebp) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(canvas, "png", baos);
                return baos.toByteArray();
            } else {
                return encodeRgbToJpeg(canvas, 0.92f);
            }
        } catch (Exception e) {
            log.debug("Failed preparing floorplan '{}': {}", imageFile, e.getMessage());
            return null;
        } finally {
            if (canvas != null) canvas.flush();
            if (oriented != null && oriented != original) oriented.flush();
            if (original != null) original.flush();
        }
    }

    public static byte[] prepareImageBytesForVision(Path imageFile, int maxDimension, float jpegQuality) {
        BufferedImage original = null;
        BufferedImage oriented = null;
        BufferedImage resized = null;
        try {
            long fileSize = Files.size(imageFile);
            if (fileSize < 20) return null;
            DetectedFormat format = detectImageFormat(imageFile);
            if (format == DetectedFormat.UNKNOWN) {
                log.debug("Rejected image '{}' with unrecognized magic bytes", imageFile);
                return null;
            }
            boolean isWebp = format == DetectedFormat.WEBP;
            int exifOrientation = format == DetectedFormat.JPEG ? readJpegExifOrientation(imageFile) : 1;

            // Zero-copy metadata check via ImageReader BEFORE full raster decode
            if (!isWebp && format != DetectedFormat.GIF && exifOrientation == 1 && fileSize < 300_000) {
                ImageMeta meta = probeImageMetadata(imageFile);
                if (meta != null && meta.valid() && !meta.hasAlpha()
                        && meta.width() <= maxDimension && meta.height() <= maxDimension) {
                    return Files.readAllBytes(imageFile);
                }
            }

            original = safeDecodeWithDimensionGuard(imageFile);
            if (original == null) {
                log.debug("Could not decode image '{}'; skipping.", imageFile);
                return null;
            }
            oriented = applyExifOrientation(original, exifOrientation);
            int width = oriented.getWidth();
            int height = oriented.getHeight();

            // Zero-copy fast path for small upright opaque JPEGs/PNGs
            if (!isWebp && format != DetectedFormat.GIF && !oriented.getColorModel().hasAlpha()
                    && exifOrientation == 1 && width <= maxDimension && height <= maxDimension
                    && fileSize < 300_000) {
                return Files.readAllBytes(imageFile);
            }

            double scale = Math.min(1.0, (double) maxDimension / Math.max(width, height));
            int newWidth = Math.max(1, (int) Math.round(width * scale));
            int newHeight = Math.max(1, (int) Math.round(height * scale));

            resized = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2d = resized.createGraphics();
            try {
                g2d.setColor(Color.WHITE);
                g2d.fillRect(0, 0, newWidth, newHeight);
                g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2d.drawImage(oriented, 0, 0, newWidth, newHeight, Color.WHITE, null);
            } finally {
                g2d.dispose();
            }

            return encodeRgbToJpeg(resized, jpegQuality);
        } catch (Exception e) {
            log.debug("Failed preparing image '{}': {}", imageFile, e.getMessage());
            return null;
        } finally {
            if (resized != null) resized.flush();
            if (oriented != null && oriented != original) oriented.flush();
            if (original != null) original.flush();
        }
    }

    private record ImageMeta(int width, int height, boolean hasAlpha, boolean valid) {}

    private static ImageMeta probeImageMetadata(Path imageFile) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(imageFile.toFile())) {
            if (iis == null) return null;
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                boolean valid = w > 0 && h > 0 && w <= MAX_IMAGE_DIM && h <= MAX_IMAGE_DIM && ((long) w * h) <= MAX_IMAGE_PIXELS;
                javax.imageio.ImageTypeSpecifier rawType = reader.getRawImageType(0);
                boolean hasAlpha = rawType == null || rawType.getColorModel().hasAlpha();
                return new ImageMeta(w, h, hasAlpha, valid);
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static BufferedImage safeDecodeWithDimensionGuard(Path imageFile) throws Exception {
        try (ImageInputStream iis = ImageIO.createImageInputStream(imageFile.toFile())) {
            if (iis == null) return null;
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > MAX_IMAGE_DIM || h > MAX_IMAGE_DIM || ((long) w * h) > MAX_IMAGE_PIXELS) {
                    log.warn("Rejected oversized image '{}' ({}x{} pixels exceeds safety limit)", imageFile, w, h);
                    return null;
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    public static int readJpegExifOrientation(Path jpegPath) {
        try (InputStream in = Files.newInputStream(jpegPath)) {
            byte[] header = in.readNBytes(256 * 1024);
            if (header.length < 4 || (header[0] & 0xFF) != 0xFF || (header[1] & 0xFF) != 0xD8) {
                return 1;
            }
            int pos = 2;
            while (pos + 3 < header.length) {
                if ((header[pos] & 0xFF) != 0xFF) {
                    break;
                }
                while (pos < header.length && (header[pos] & 0xFF) == 0xFF) {
                    pos++;
                }
                if (pos >= header.length) break;
                int marker = header[pos++] & 0xFF;
                if (marker == 0xD9 || marker == 0xDA) { // EOI or SOS
                    break;
                }
                if (marker == 0x00 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                    continue;
                }
                if (pos + 1 >= header.length) break;
                int segLen = ((header[pos] & 0xFF) << 8) | (header[pos + 1] & 0xFF);
                if (segLen < 2 || pos + segLen > header.length) break;

                if (marker == 0xE1 && segLen >= 14) {
                    int dataStart = pos + 2;
                    if (header[dataStart] == 'E' && header[dataStart + 1] == 'x' && header[dataStart + 2] == 'i'
                            && header[dataStart + 3] == 'f' && header[dataStart + 4] == 0 && header[dataStart + 5] == 0) {
                        int tiffStart = dataStart + 6;
                        if (tiffStart + 8 <= pos + segLen) {
                            boolean littleEndian;
                            if (header[tiffStart] == 'I' && header[tiffStart + 1] == 'I') {
                                littleEndian = true;
                            } else if (header[tiffStart] == 'M' && header[tiffStart + 1] == 'M') {
                                littleEndian = false;
                            } else {
                                break;
                            }
                            int ifdOffset = readInt32(header, tiffStart + 4, littleEndian);
                            long ifdPosLong = (long) tiffStart + Integer.toUnsignedLong(ifdOffset);
                            if (ifdOffset >= 8 && ifdPosLong >= 0 && ifdPosLong + 2 <= pos + segLen) {
                                int ifdPos = (int) ifdPosLong;
                                int entries = readUInt16(header, ifdPos, littleEndian);
                                for (int i = 0; i < entries; i++) {
                                    int entryPos = ifdPos + 2 + (i * 12);
                                    if (entryPos + 12 > pos + segLen) break;
                                    int tag = readUInt16(header, entryPos, littleEndian);
                                    if (tag == 0x0112) { // EXIF Orientation tag
                                        int type = readUInt16(header, entryPos + 2, littleEndian);
                                        int count = readInt32(header, entryPos + 4, littleEndian);
                                        if (type == 3 && count == 1) {
                                            int val = readUInt16(header, entryPos + 8, littleEndian);
                                            if (val >= 1 && val <= 8) {
                                                return val;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                pos += segLen;
            }
        } catch (Exception e) {
            log.debug("EXIF orientation parse skipped (defaulting to orientation 1): {}", e.getMessage());
        }
        return 1;
    }

    private static int readUInt16(byte[] buf, int offset, boolean littleEndian) {
        if (littleEndian) {
            return (buf[offset] & 0xFF) | ((buf[offset + 1] & 0xFF) << 8);
        }
        return ((buf[offset] & 0xFF) << 8) | (buf[offset + 1] & 0xFF);
    }

    private static int readInt32(byte[] buf, int offset, boolean littleEndian) {
        if (littleEndian) {
            return (buf[offset] & 0xFF)
                | ((buf[offset + 1] & 0xFF) << 8)
                | ((buf[offset + 2] & 0xFF) << 16)
                | ((buf[offset + 3] & 0xFF) << 24);
        }
        return ((buf[offset] & 0xFF) << 24)
            | ((buf[offset + 1] & 0xFF) << 16)
            | ((buf[offset + 2] & 0xFF) << 8)
            | (buf[offset + 3] & 0xFF);
    }

    private static BufferedImage applyExifOrientation(BufferedImage src, int orientation) {
        if (src == null || orientation <= 1 || orientation > 8) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        int destW = (orientation >= 5) ? h : w;
        int destH = (orientation >= 5) ? w : h;

        AffineTransform tx = new AffineTransform();
        switch (orientation) {
            case 2 -> {
                tx.translate(w, 0);
                tx.scale(-1.0, 1.0);
            }
            case 3 -> {
                tx.translate(w, h);
                tx.rotate(Math.PI);
            }
            case 4 -> {
                tx.translate(0, h);
                tx.scale(1.0, -1.0);
            }
            case 5 -> {
                tx.rotate(-Math.PI / 2.0);
                tx.scale(-1.0, 1.0);
            }
            case 6 -> {
                tx.translate(h, 0);
                tx.rotate(Math.PI / 2.0);
            }
            case 7 -> {
                tx.translate(h, w);
                tx.rotate(Math.PI / 2.0);
                tx.scale(-1.0, 1.0);
            }
            case 8 -> {
                tx.translate(0, w);
                tx.rotate(-Math.PI / 2.0);
            }
            default -> {
                return src;
            }
        }

        BufferedImage out = new BufferedImage(destW, destH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2d = out.createGraphics();
        try {
            g2d.setColor(Color.WHITE);
            g2d.fillRect(0, 0, destW, destH);
            g2d.drawImage(src, tx, null);
        } finally {
            g2d.dispose();
        }
        return out;
    }

    public static byte[] encodeRgbToJpeg(BufferedImage img, float jpegQuality) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpg");
        if (writers.hasNext()) {
            ImageWriter writer = writers.next();
            try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
                writer.setOutput(ios);
                ImageWriteParam param = writer.getDefaultWriteParam();
                if (param.canWriteCompressed()) {
                    param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                    param.setCompressionQuality(jpegQuality);
                }
                writer.write(null, new IIOImage(img, null, null), param);
            } finally {
                writer.dispose();
            }
            return baos.toByteArray();
        } else {
            ImageIO.write(img, "jpg", baos);
            return baos.toByteArray();
        }
    }
}
