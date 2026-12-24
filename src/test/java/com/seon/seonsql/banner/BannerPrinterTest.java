package com.seon.seonsql.banner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class BannerPrinterTest {

    @Test
    @DisplayName("L-4 배너는 META-INF/seonsql 아래에서 읽고 루트 banner.txt 는 배포물에 없다")
    void bannerLivesUnderMetaInf() {
        assertNotNull(BannerPrinter.class.getResource("/META-INF/seonsql/banner.txt"));
        assertNull(BannerPrinter.class.getResource("/banner.txt"));
        assertFalse(BannerPrinter.loadBanner().isEmpty());
    }
}
