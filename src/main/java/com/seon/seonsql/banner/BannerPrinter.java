package com.seon.seonsql.banner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

public final class BannerPrinter {
    // not /banner.txt: Spring Boot would print a root banner.txt as the application banner
    private static final String BANNER_RESOURCE = "/META-INF/seonsql/banner.txt";
    private static final String ANSI_BRIGHT_GREEN = "\u001B[92m";
    private static final String ANSI_DEFAULT = "\u001B[0m";
    private static final AtomicBoolean PRINTED = new AtomicBoolean(false);

    private BannerPrinter() {
    }

    public static void printOnce() {
        if (Boolean.getBoolean("seonsql.banner.disabled")) {
            return;
        }
        if (PRINTED.compareAndSet(false, true)) {
            String rendered = loadBanner();
            if (!rendered.isEmpty()) {
                System.out.println(rendered);
            }
        }
    }

    public static String loadBanner() {
        try (InputStream is = BannerPrinter.class.getResourceAsStream(BANNER_RESOURCE)) {
            if (is == null) {
                return "";
            }
            String raw = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            return raw.replace("${AnsiColor.BRIGHT_GREEN}", ANSI_BRIGHT_GREEN)
                    .replace("${AnsiColor.DEFAULT}", ANSI_DEFAULT);
        } catch (IOException e) {
            return "";
        }
    }

    public static void resetForTest() {
        PRINTED.set(false);
    }
}
