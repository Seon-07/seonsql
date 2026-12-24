package com.seon.seonsql.tx;

import com.seon.seonsql.catalog.CatalogManager;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.MvccVersionStore.VersionNode;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Restore point of a transaction or statement: page and version images, catalog marks, index journal mark. */
public final class Savepoint {
    private final Map<String, TableMark> tableMarks;
    private final int indexJournalMark;
    private CatalogManager.Snapshot catalogImage;
    private final Map<Integer, PageImage> pageImages = new LinkedHashMap<>();
    private final Set<Integer> newPages = new HashSet<>();
    private final Map<String, VersionImage> versionImages = new LinkedHashMap<>();

    public Savepoint(Map<String, TableMark> tableMarks, int indexJournalMark) {
        this.tableMarks = Map.copyOf(tableMarks);
        this.indexJournalMark = indexJournalMark;
    }

    /** @return catalog state taken right before the first DDL of this scope, or null if none */
    public CatalogManager.Snapshot getCatalogImage() {
        return catalogImage;
    }

    public void captureCatalogImage(CatalogManager.Snapshot image) {
        if (catalogImage == null) {
            catalogImage = image;
        }
    }

    public Map<String, TableMark> getTableMarks() {
        return tableMarks;
    }

    public int getIndexJournalMark() {
        return indexJournalMark;
    }

    public Map<Integer, PageImage> getPageImages() {
        return Collections.unmodifiableMap(pageImages);
    }

    /** @return row versions from right before the first DDL on each table whose schema this scope changed */
    public Map<String, VersionImage> getVersionImages() {
        return Collections.unmodifiableMap(versionImages);
    }

    public boolean covers(int pageId) {
        return pageImages.containsKey(pageId) || newPages.contains(pageId);
    }

    /** @return true when this scope had no record of the page yet and keeps the given image */
    public boolean captureImage(int pageId, PageImage image) {
        if (covers(pageId)) {
            return false;
        }
        pageImages.put(pageId, image);
        return true;
    }

    public void forgetImage(int pageId) {
        pageImages.remove(pageId);
    }

    public void recordNewPage(int pageId) {
        if (!covers(pageId)) {
            newPages.add(pageId);
        }
    }

    public void captureVersions(String tableKey, VersionImage image) {
        versionImages.putIfAbsent(tableKey, image);
    }

    /** @param rowUndoMark size of the row undo log when taken; the image already holds the changes before that */
    public record PageImage(byte[] bytes, int rowUndoMark) {
    }

    /** @param rowUndoMark size of the row undo log when taken; the image already holds the changes before that */
    public record VersionImage(Map<RecordId, VersionNode> versions, int rowUndoMark) {
    }

    /** Page count and auto-increment counter of a table when the scope began. */
    public record TableMark(int pageCount, long autoIncrementCounter) {
    }
}
