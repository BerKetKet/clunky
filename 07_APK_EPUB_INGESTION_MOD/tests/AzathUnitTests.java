package com.amazon.kindle.epub.tests;

import com.amazon.kindle.epub.CoverOverlayView;
import com.amazon.kindle.epub.EpubTranscoder;
import com.amazon.kindle.epub.catalog.SafeHttp;
import com.amazon.kindle.epub.ingest.AzathLibrarySync;
import com.amazon.kindle.epub.ingest.EpubMetadataExtractor;
import com.amazon.kindle.epub.ingest.ExternalEpubActivity;
import com.amazon.kindle.epub.ingest.FolioMetadataBackup;
import com.amazon.kindle.epub.ingest.FolioMetadataDb;
import com.amazon.kindle.epub.ingest.FolioWebBrowserDialog;
import com.amazon.kindle.epub.ingest.MetadataEnricher;

import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pure-JVM unit tests for Round 163-165 Android-free helpers:
 *   - AzathLibrarySync.planReconcile / isCacheEntryReferenced / sanitizeFilenameBase
 *   - MetadataEnricher.isAcceptableMatch
 *   - EpubMetadataExtractor.normalizeIsbn / normalizeAuthor / normalizePubDate
 */
public final class AzathUnitTests {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean cond) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + name);
        }
    }

    private static void checkEq(String name, String expected, String actual) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + name + " | expected=" + expected + " actual=" + actual);
        }
    }

    public static void main(String[] args) {
        testPlanReconcile();
        testCacheBoundaryMatching();
        testIsAcceptableMatch();
        testNormalizeIsbn();
        testNormalizeAuthor();
        testAuthorDeduplication();
        testNormalizePubDate();
        testSanitizeFilenameBase();
        testExtractBookKeyFromFilename();
        testKfxMagicAndPathGuards();
        testSecurityHelpers();
        testRound167Helpers();
        testRound168Task1Helpers();
        testRound168Task2GenreCleanup();
        testRound168Task3TimeoutAndSubtitle();
        testRound168Task4ReconcileSummary();
        testRound168Task6StandardEbooksUrlNormalization();
        testRound168Task8OrderInterpolation();
        testRound169Task2SweepSelection();
        testRound169Task4RawKindleEpubDiscovery();
        testRound169Task5AuthorMatches();
        testRound169Task6PersonalNameAndGeographicSubjects();
        testRound169Task7DebugSwitchMigration();
        testRound170Task1DiacriticsAndNonLatin();
        testRound170Task3CrashResilience();

        System.out.println("AzathUnitTests: passed=" + passed + " failed=" + failed + " total=" + (passed + failed));
        if (failed > 0) {
            System.err.println("TOTAL FAILED: " + failed);
            System.exit(1);
        }
    }

    private static void testPlanReconcile() {
        // 1. Healthy scan with 1 missing file out of 5 -> deletes expected row
        List<AzathLibrarySync.BookEntry> recs = new ArrayList<>();
        recs.add(new AzathLibrarySync.BookEntry("FOLIO_1", "/sdcard/kindle/b1.kfx", true));
        recs.add(new AzathLibrarySync.BookEntry("FOLIO_2", "/sdcard/kindle/b2.kfx", true));
        recs.add(new AzathLibrarySync.BookEntry("FOLIO_3", "/sdcard/kindle/b3.kfx", true));
        recs.add(new AzathLibrarySync.BookEntry("FOLIO_4", "/sdcard/kindle/b4.kfx", true));
        recs.add(new AzathLibrarySync.BookEntry("FOLIO_5", "/sdcard/kindle/b5.kfx", false));
        Set<String> paths = new HashSet<>(Arrays.asList(
                "/sdcard/kindle/b1.kfx", "/sdcard/kindle/b2.kfx", "/sdcard/kindle/b3.kfx", "/sdcard/kindle/b4.kfx"));
        Set<String> names = new HashSet<>(Arrays.asList("b1.kfx", "b2.kfx", "b3.kfx", "b4.kfx"));
        AzathLibrarySync.ScanResult healthyScan = new AzathLibrarySync.ScanResult(true, true, paths, names);

        AzathLibrarySync.ReconcilePlan p1 = AzathLibrarySync.planReconcile(
                healthyScan, recs, Arrays.asList("b1.epub.kfx", "orphan.epub.kfx"));
        check("planReconcile healthy skipDestructive=false", !p1.skipDestructive);
        check("planReconcile healthy circuitBreaker=false", !p1.circuitBreakerTripped);
        check("planReconcile healthy deletes FOLIO_5", p1.dbKeysToDelete.equals(Collections.singletonList("FOLIO_5")));
        check("planReconcile healthy prunes orphan.epub.kfx", p1.cacheNamesToPrune.equals(Collections.singletonList("orphan.epub.kfx")));

        // 2. Unhealthy /sdcard/kindle scan when DB has /sdcard/kindle rows -> aborts ALL deletes & cache prune
        AzathLibrarySync.ScanResult unhealthySd = new AzathLibrarySync.ScanResult(
                false, true, Collections.<String>emptySet(), Collections.<String>emptySet());
        AzathLibrarySync.ReconcilePlan p2 = AzathLibrarySync.planReconcile(
                unhealthySd, recs, Arrays.asList("b1.epub.kfx", "orphan.epub.kfx"));
        check("planReconcile unhealthy skipDestructive=true", p2.skipDestructive);
        check("planReconcile unhealthy 0 deletes", p2.dbKeysToDelete.isEmpty());
        check("planReconcile unhealthy 0 cache prunes", p2.cacheNamesToPrune.isEmpty());

        // 3. Circuit breaker: >50% missing -> aborts ALL deletes
        List<AzathLibrarySync.BookEntry> majorityMissing = Arrays.asList(
                new AzathLibrarySync.BookEntry("FOLIO_1", "/sdcard/kindle/b1.kfx", true),
                new AzathLibrarySync.BookEntry("FOLIO_2", "/sdcard/kindle/b2.kfx", false),
                new AzathLibrarySync.BookEntry("FOLIO_3", "/sdcard/kindle/b3.kfx", false));
        AzathLibrarySync.ReconcilePlan p3 = AzathLibrarySync.planReconcile(
                healthyScan, majorityMissing, Collections.<String>emptyList());
        check("planReconcile circuit breaker >50% tripped", p3.circuitBreakerTripped);
        check("planReconcile circuit breaker >50% 0 deletes", p3.dbKeysToDelete.isEmpty());

        // 4. Circuit breaker: >10 missing out of 30 -> aborts ALL deletes
        List<AzathLibrarySync.BookEntry> thirtyRows = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            thirtyRows.add(new AzathLibrarySync.BookEntry("FOLIO_" + i, "/sdcard/kindle/b" + i + ".kfx", i >= 11));
        }
        AzathLibrarySync.ReconcilePlan p4 = AzathLibrarySync.planReconcile(
                healthyScan, thirtyRows, Collections.<String>emptyList());
        check("planReconcile circuit breaker >10 tripped", p4.circuitBreakerTripped);
        check("planReconcile circuit breaker >10 0 deletes", p4.dbKeysToDelete.isEmpty());

        // 5. Task 3: missing folio_library (!exists) treated as healthy-empty allowing epub_cache prune
        java.io.File nonExistentPriv = new java.io.File("/tmp/azath_unit_nonexistent_folio_library_dir_12345");
        check("missing folio_library treated as healthy-empty",
                AzathLibrarySync.isPrivateLibraryDirHealthy(nonExistentPriv));
        AzathLibrarySync.ScanResult healthyWithEmptyPriv = new AzathLibrarySync.ScanResult(
                true,
                AzathLibrarySync.isPrivateLibraryDirHealthy(nonExistentPriv),
                paths,
                names);
        AzathLibrarySync.ReconcilePlan p5 = AzathLibrarySync.planReconcile(
                healthyWithEmptyPriv,
                recs.subList(0, 4),
                Arrays.asList("b1.epub.kfx", "stale_orphan.epub.kfx"));
        check("missing folio_library still allows epub_cache prune",
                p5.cacheNamesToPrune.equals(Collections.singletonList("stale_orphan.epub.kfx")));

        // 6. Task 3: force=true bypasses circuit breaker while force=false still aborts
        AzathLibrarySync.ReconcilePlan p6NoForce = AzathLibrarySync.planReconcile(
                healthyScan, thirtyRows, Arrays.asList("orphan_cb.epub.kfx"), false);
        check("force=false circuit breaker aborts deletes", p6NoForce.circuitBreakerTripped && p6NoForce.dbKeysToDelete.isEmpty());
        check("force=false circuit breaker skips cache prune", p6NoForce.cacheNamesToPrune.isEmpty());
        AzathLibrarySync.ReconcilePlan p6Force = AzathLibrarySync.planReconcile(
                healthyScan, thirtyRows, Arrays.asList("orphan_cb.epub.kfx"), true);
        check("force=true bypasses circuit breaker", !p6Force.circuitBreakerTripped && p6Force.dbKeysToDelete.size() == 11);
        check("force=true allows cache prune", p6Force.cacheNamesToPrune.equals(Collections.singletonList("orphan_cb.epub.kfx")));
    }

    private static void testCacheBoundaryMatching() {
        Set<String> active = new HashSet<>(Collections.singletonList("book.kfx"));
        check("cache exact .epub.kfx matches", AzathLibrarySync.isCacheEntryReferenced("book.epub.kfx", active));
        check("cache exact .epub.sdr matches", AzathLibrarySync.isCacheEntryReferenced("book.epub.sdr", active));
        check("cache exact .epub.kfx.cover.jpg matches", AzathLibrarySync.isCacheEntryReferenced("book.epub.kfx.cover.jpg", active));
        check("cache Book2 does NOT match Book", !AzathLibrarySync.isCacheEntryReferenced("book2.epub.kfx", active));
        check("cache Book_Extra does NOT match Book", !AzathLibrarySync.isCacheEntryReferenced("book_extra.epub.kfx", active));
    }

    private static void testIsAcceptableMatch() {
        // Exact ISBN match -> true even if title/author formatting differs
        check("match exact ISBN", MetadataEnricher.isAcceptableMatch(
                "Dune", "Frank Herbert", "978-0-441-17271-9",
                "Dune Messiah", "Other", "9780441172719"));

        // Matching title + matching author (case/punctuation/article differences) -> true
        check("match title+author normalized", MetadataEnricher.isAcceptableMatch(
                "The Great Gatsby", "F. Scott Fitzgerald", "",
                "Great Gatsby!", "Fitzgerald, Francis Scott", ""));

        // Matching title + mismatched author -> false (closes R164 T8)
        check("reject matching title + mismatched author", !MetadataEnricher.isAcceptableMatch(
                "The Great Gatsby", "Completely Wrong Author XYZ", "",
                "The Great Gatsby", "F. Scott Fitzgerald", ""));

        // Mismatched title + matching author -> false
        check("reject mismatched title + matching author", !MetadataEnricher.isAcceptableMatch(
                "Brave New World", "Aldous Huxley", "",
                "Island", "Aldous Huxley", ""));

        // Task 5: Unknown/blank author rejected single-doc without ISBN; requires ISBN OR limit=3 agreeing first author
        check("Unknown Author without ISBN single-doc rejected", !MetadataEnricher.isAcceptableMatch(
                "The Odyssey", "Unknown Author", "",
                "Odyssey", "Homer", ""));
        check("Blank Author with exact ISBN -> true", MetadataEnricher.isAcceptableMatch(
                "The Odyssey", "", "9780140268867",
                "Odyssey", "Homer", "978-0-14-026886-7"));
        check("Unknown Author limit=3 all agree first author -> accepted",
                MetadataEnricher.selectAcceptedCandidateIndex(
                        "The Odyssey", "Unknown Author", "",
                        Arrays.asList("Odyssey", "The Odyssey", "Odyssey"),
                        Arrays.asList("Homer", "Homer", "Homer"),
                        Arrays.asList("", "", "")) == 0);
        check("Unknown Author limit=3 disagreeing authors -> rejected",
                MetadataEnricher.selectAcceptedCandidateIndex(
                        "The Odyssey", "Unknown Author", "",
                        Arrays.asList("Odyssey", "2001: A Space Odyssey", "Odyssey"),
                        Arrays.asList("Homer", "Arthur C. Clarke", "Homer"),
                        Arrays.asList("", "", "")) == -1);
        check("Unknown Author unrelated title -> false", !MetadataEnricher.isAcceptableMatch(
                "The Odyssey", "Unknown Author", "",
                "Iliad", "Homer", ""));
    }

    private static void testNormalizeIsbn() {
        checkEq("ISBN-13 valid", "9780441172719", EpubMetadataExtractor.normalizeIsbn("urn:isbn:978-0-441-17271-9"));
        checkEq("ISBN-10 X valid", "080442957X", EpubMetadataExtractor.normalizeIsbn("ISBN: 0-8044-2957-x"));
        checkEq("ISBN-13 bad checksum rejected", "", EpubMetadataExtractor.normalizeIsbn("9780441172710"));
        checkEq("UUID rejected", "", EpubMetadataExtractor.normalizeIsbn("urn:uuid:550e8400-e29b-41d4-a716-446655440000"));
        checkEq("Calibre ID rejected", "", EpubMetadataExtractor.normalizeIsbn("calibre:1234567890"));
        checkEq("URL rejected", "", EpubMetadataExtractor.normalizeIsbn("https://example.com/9780441172719"));
    }

    private static void testNormalizeAuthor() {
        checkEq("Last, First", "Aldous Huxley", EpubMetadataExtractor.normalizeAuthor("Huxley, Aldous"));
        checkEq("Last, First, Jr.", "John Smith Jr.", EpubMetadataExtractor.normalizeAuthor("Smith, John, Jr."));
        checkEq("Multi-author semicolon", "Aldous Huxley; George Orwell",
                EpubMetadataExtractor.normalizeAuthor("Huxley, Aldous; Orwell, George"));
        checkEq("Plain First Last untouched", "Peter Watts", EpubMetadataExtractor.normalizeAuthor("Peter Watts"));
    }

    private static void testAuthorDeduplication() {
        // Exact case-insensitive equality per '; '-separated author; never substring .contains()
        checkEq("Do not drop 'Li' when 'Alice' is present", "Alice; Li",
                EpubMetadataExtractor.appendDistinctAuthor("Alice", "Li"));
        checkEq("Deduplicate 'li' when 'Li; Alice' already present", "Li; Alice",
                EpubMetadataExtractor.appendDistinctAuthor("Li; Alice", "li"));
        checkEq("normalizeAuthor deduplicates duplicate semicolon entries case-insensitively",
                "Aldous Huxley; Li; Alice",
                EpubMetadataExtractor.normalizeAuthor("Huxley, Aldous; Li; Alice; li; huxley, aldous"));

        StringBuilder descSb = new StringBuilder();
        for (int i = 0; i < 4500; i++) descSb.append('x');
        check("truncateDescription caps at 4000 chars",
                EpubMetadataExtractor.truncateDescription(descSb.toString()).length() == 4000);
    }

    private static void testNormalizePubDate() {
        checkEq("Human readable date extracts year", "2010", EpubMetadataExtractor.normalizePubDate("July 5, 2010"));
        checkEq("ISO timestamp T", "2014-06-06", EpubMetadataExtractor.normalizePubDate("2014-06-06T00:00:00Z"));
        checkEq("ISO timestamp space", "2000-07-15", EpubMetadataExtractor.normalizePubDate("2000-07-15 00:00:00+01:00"));
        checkEq("Year only", "2010", EpubMetadataExtractor.normalizePubDate("2010"));
        checkEq("Historical year", "1932", EpubMetadataExtractor.normalizePubDate("1932"));
        checkEq("Garbage string returns empty", "", EpubMetadataExtractor.normalizePubDate("unknown / undated"));
        checkEq("Out-of-range year returns empty", "", EpubMetadataExtractor.normalizePubDate("99999"));
        checkEq("Time-only ISO garbage returns empty", "", EpubMetadataExtractor.normalizePubDate("T12:00:00Z"));
        checkEq("Blank returns empty", "", EpubMetadataExtractor.normalizePubDate("   "));
    }

    private static void testSanitizeFilenameBase() {
        checkEq("Path traversal stripped", "etc_passwd_FOLIO_1234",
                AzathLibrarySync.sanitizeFilenameBase("../../../etc/passwd", "FOLIO_1234"));
        StringBuilder lb = new StringBuilder();
        for (int i = 0; i < 140; i++) lb.append('A');
        String longTitle = lb.toString();
        String sanitizedLong = AzathLibrarySync.sanitizeFilenameBase(longTitle, "FOLIO_ABCDEF123456");
        check("Long title capped <= 80 chars", sanitizedLong.length() <= 80 && sanitizedLong.endsWith("_FOLIO_ABCDEF123456"));
        checkEq("Emoji/blank fallback", "Book_FOLIO_1234",
                AzathLibrarySync.sanitizeFilenameBase("📚✨", "FOLIO_1234"));
    }

    private static void testExtractBookKeyFromFilename() {
        checkEq("Standard _FOLIO_<hex>.kfx", "FOLIO_DB72217519E6",
                FolioMetadataDb.extractBookKeyFromFilename("Blindsight_FOLIO_DB72217519E6.kfx"));
        checkEq("Multiple underscores before _FOLIO_", "FOLIO_16116B0F7724",
                FolioMetadataDb.extractBookKeyFromFilename("A_Spy_in_the_House_of_Love_FOLIO_16116B0F7724.kfx"));
        checkEq("Missing _FOLIO_ suffix -> null", null,
                FolioMetadataDb.extractBookKeyFromFilename("hesiod.kfx"));
        checkEq("Malformed non-hex suffix -> null", null,
                FolioMetadataDb.extractBookKeyFromFilename("Bad_Book_FOLIO_ZZZZZZZZZZZZ.kfx"));
        checkEq("Malformed short suffix -> null", null,
                FolioMetadataDb.extractBookKeyFromFilename("Bad_Book_FOLIO_123.kfx"));
        checkEq("Malformed trailing token after hex -> null", null,
                FolioMetadataDb.extractBookKeyFromFilename("Bad_FOLIO_DB72217519E6_copy.kfx"));
        checkEq("Null filename -> null", null,
                FolioMetadataDb.extractBookKeyFromFilename(null));
    }

    private static void testKfxMagicAndPathGuards() {
        try {
            File tmpValid = File.createTempFile("azath_kfx_valid_", ".kfx.part");
            try (FileOutputStream fos = new FileOutputStream(tmpValid)) {
                byte[] b = new byte[256];
                b[0] = 'C'; b[1] = 'O'; b[2] = 'N'; b[3] = 'T';
                fos.write(b);
            }
            check("isValidKfxPart accepts 256B CONT header", ExternalEpubActivity.isValidKfxPart(tmpValid));

            File tmpBadMagic = File.createTempFile("azath_kfx_bad_", ".kfx.part");
            try (FileOutputStream fos = new FileOutputStream(tmpBadMagic)) {
                byte[] b = new byte[256];
                b[0] = (byte) 0xFF; b[1] = (byte) 0xFF; b[2] = 'X'; b[3] = 'Y';
                fos.write(b);
            }
            check("isValidKfxPart rejects non-CONT header", !ExternalEpubActivity.isValidKfxPart(tmpBadMagic));

            File tmpTooSmall = File.createTempFile("azath_kfx_tiny_", ".kfx.part");
            try (FileOutputStream fos = new FileOutputStream(tmpTooSmall)) {
                fos.write(new byte[] { 'C', 'O', 'N', 'T', 1, 2 });
            }
            check("isValidKfxPart rejects <128B CONT header", !ExternalEpubActivity.isValidKfxPart(tmpTooSmall));

            tmpValid.delete();
            tmpBadMagic.delete();
            tmpTooSmall.delete();
        } catch (Exception e) {
            check("KFX temp file magic test threw unexpected exception: " + e, false);
        }

        check("Private path inside /data/data/<pkg> blocked",
                ExternalEpubActivity.isPathInsideOrEqual("/data/data/com.azath.reader/databases/kindle_library.db", "/data/data/com.azath.reader"));
        check("Private path exact root blocked",
                ExternalEpubActivity.isPathInsideOrEqual("/data/user/0/com.azath.reader", "/data/user/0/com.azath.reader"));
        check("Sibling pkg prefix NOT falsely blocked",
                !ExternalEpubActivity.isPathInsideOrEqual("/data/user/0/com.azath.reader2/book.epub", "/data/user/0/com.azath.reader"));
    }

    private static void testSecurityHelpers() {
        // Content-Disposition filename sanitization
        checkEq("Content-Disposition traversal stripped", "passwd.epub",
                FolioWebBrowserDialog.sanitizeDownloadFilename("attachment; filename=\"../../etc/passwd\"", null));
        checkEq("Content-Disposition control/NUL stripped", "My_Book_1.epub",
                FolioWebBrowserDialog.sanitizeDownloadFilename("attachment; filename=\"My Book\u0000\n 1.epub\"", null));
        checkEq("Content-Disposition UTF-8 filename* parsed", "Blindsight.epub",
                FolioWebBrowserDialog.sanitizeDownloadFilename("attachment; filename*=UTF-8''/evil/dir/Blindsight.epub", null));
        StringBuilder longCd = new StringBuilder("attachment; filename=\"");
        for (int i = 0; i < 140; i++) longCd.append('Z');
        longCd.append(".epub\"");
        String sanLongCd = FolioWebBrowserDialog.sanitizeDownloadFilename(longCd.toString(), null);
        check("Content-Disposition capped <= 80 chars and ends .epub",
                sanLongCd.length() <= 80 && sanLongCd.endsWith(".epub"));

        // ZIP slip entry guard
        check("Normal EPUB entry safe", EpubTranscoder.isSafeZipEntryName("OEBPS/Text/chapter_01.xhtml"));
        check("Zip-slip .. segment rejected", !EpubTranscoder.isSafeZipEntryName("OEBPS/../../etc/passwd"));
        check("Percent-encoded %2e%2e rejected", !EpubTranscoder.isSafeZipEntryName("%2e%2e/secret"));
        check("NUL char in ZIP entry rejected", !EpubTranscoder.isSafeZipEntryName("OEBPS/ch1.xhtml\u0000.png"));

        // Backup validation helpers
        check("Valid /sdcard/kindle backup kfx path accepted",
                FolioMetadataBackup.isValidBackupBookPath("/sdcard/kindle/Blindsight_FOLIO_DB72217519E6.kfx"));
        check("Backup path with .. rejected",
                !FolioMetadataBackup.isValidBackupBookPath("/sdcard/kindle/../../etc/evil.kfx"));
        check("Backup path targeting databases rejected",
                !FolioMetadataBackup.isValidBackupBookPath("/data/data/com.azath.reader/databases/kindle_library.db"));
        check("Backup non-.kfx path rejected",
                !FolioMetadataBackup.isValidBackupBookPath("/sdcard/kindle/note.txt"));
        check("Backup goal clamped <= 1000", FolioMetadataBackup.clampReadingGoal(50000) == 1000);
        check("Backup rating clamped <= 5", FolioMetadataBackup.clampStarRating(99) == 5);
    }

    private static void testRound167Helpers() {
        // Task 4: parsePubDateToEpochMs + toSortableText
        Long dIso = FolioMetadataDb.parsePubDateToEpochMs("2022-03-15");
        check("parsePubDateToEpochMs YYYY-MM-DD exact UTC", dIso != null && dIso == 1647302400000L);
        Long dTs = FolioMetadataDb.parsePubDateToEpochMs("2021-10-21T14:30:00Z");
        check("parsePubDateToEpochMs ISO timestamp UTC day", dTs != null && dTs == 1634774400000L);
        Long dYr = FolioMetadataDb.parsePubDateToEpochMs("1981");
        check("parsePubDateToEpochMs YYYY exact UTC",
                dYr != null && dYr == java.time.Instant.parse("1981-01-01T00:00:00Z").toEpochMilli());
        check("parsePubDateToEpochMs null -> null", FolioMetadataDb.parsePubDateToEpochMs(null) == null);
        check("parsePubDateToEpochMs empty -> null", FolioMetadataDb.parsePubDateToEpochMs("   ") == null);
        check("parsePubDateToEpochMs text -> null", FolioMetadataDb.parsePubDateToEpochMs("19th century") == null);
        check("parsePubDateToEpochMs bad month -> null", FolioMetadataDb.parsePubDateToEpochMs("2022-13-40") == null);
        check("parsePubDateToEpochMs out-of-range year -> null", FolioMetadataDb.parsePubDateToEpochMs("3000") == null);
        checkEq("toSortableText trims & lowercases", "george eliot", FolioMetadataDb.toSortableText("  George Eliot "));
        checkEq("toSortableText null -> empty", "", FolioMetadataDb.toSortableText(null));

        // Task 2: Attempt-isolated .part naming + shared deadline math
        File baseKfx = new File("/sdcard/kindle/Book_FOLIO_1234.kfx");
        File pInproc = ExternalEpubActivity.buildAttemptPartFile(baseKfx, "inproc");
        File pNative1 = ExternalEpubActivity.buildAttemptPartFile(baseKfx, "native1");
        check("Attempt .part files are unique per attempt", !pInproc.getName().equals(pNative1.getName()));
        check("Attempt inproc .part name", pInproc.getName().equals("Book_FOLIO_1234.kfx.part.inproc"));
        check("isPartArtifactName recognizes attempt .part.<tag>", AzathLibrarySync.isPartArtifactName("book.kfx.part.inproc"));
        check("isPartArtifactName recognizes .part.cover.jpg", AzathLibrarySync.isPartArtifactName("book.kfx.part.cover.jpg"));
        check("isPartArtifactName rejects final .kfx", !AzathLibrarySync.isPartArtifactName("book.kfx"));

        long deadline = ExternalEpubActivity.computeDeadlineNanos(1_000_000_000L, 10L);
        check("computeDeadlineNanos adds timeout ns", deadline == 11_000_000_000L);
        check("remainingTimeoutMs mid-budget", ExternalEpubActivity.remainingTimeoutMs(6_000_000_000L, deadline) == 5000L);
        check("remainingTimeoutMs expired -> 0", ExternalEpubActivity.remainingTimeoutMs(12_000_000_000L, deadline) == 0L);
        check("shouldRunFallback true when primary failed cleanly within budget",
                ExternalEpubActivity.shouldRunFallback(false, false, false, 6_000_000_000L, deadline));
        check("shouldRunFallback false when primary succeeded",
                !ExternalEpubActivity.shouldRunFallback(true, false, false, 6_000_000_000L, deadline));
        check("shouldRunFallback false on primary timeout",
                !ExternalEpubActivity.shouldRunFallback(false, true, false, 6_000_000_000L, deadline));
        check("shouldRunFallback false on cancel",
                !ExternalEpubActivity.shouldRunFallback(false, false, true, 6_000_000_000L, deadline));
        check("shouldRunFallback false after deadline",
                !ExternalEpubActivity.shouldRunFallback(false, false, false, 12_000_000_000L, deadline));

        // Task 3: Cancelable lock wait loop
        ReentrantLock freeLock = new ReentrantLock();
        AtomicInteger freeWaits = new AtomicInteger(0);
        boolean gotFree = ExternalEpubActivity.acquireLockCancelable(
                freeLock, new AtomicBoolean(false), freeWaits::incrementAndGet, 20L);
        check("acquireLockCancelable immediate acquire when unlocked", gotFree && freeWaits.get() == 0);
        if (gotFree && freeLock.isHeldByCurrentThread()) freeLock.unlock();

        final ReentrantLock contendedLock = new ReentrantLock();
        final CountDownLatch lockedLatch = new CountDownLatch(1);
        final CountDownLatch releaseWaiter = new CountDownLatch(1);
        Thread holder1 = new Thread(() -> {
            contendedLock.lock();
            lockedLatch.countDown();
            try { releaseWaiter.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            contendedLock.unlock();
        });
        holder1.start();
        try {
            lockedLatch.await(2, TimeUnit.SECONDS);
            final AtomicBoolean cancelFlag = new AtomicBoolean(false);
            final AtomicInteger waitCalls = new AtomicInteger(0);
            boolean acquiredWhileCancelled = ExternalEpubActivity.acquireLockCancelable(
                    contendedLock, cancelFlag, () -> {
                        waitCalls.incrementAndGet();
                        cancelFlag.set(true);
                    }, 20L);
            check("acquireLockCancelable aborts on cancel while waiting",
                    !acquiredWhileCancelled && waitCalls.get() >= 1 && !contendedLock.isHeldByCurrentThread());
        } catch (InterruptedException ie) {
            check("Contended cancel test interrupted", false);
        } finally {
            releaseWaiter.countDown();
            try { holder1.join(2000L); } catch (InterruptedException ignored) {}
        }

        final ReentrantLock releaseLock = new ReentrantLock();
        final CountDownLatch lockedLatch2 = new CountDownLatch(1);
        final CountDownLatch waitingSeen = new CountDownLatch(1);
        Thread holder2 = new Thread(() -> {
            releaseLock.lock();
            lockedLatch2.countDown();
            try { waitingSeen.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            try { Thread.sleep(30L); } catch (InterruptedException ignored) {}
            releaseLock.unlock();
        });
        holder2.start();
        try {
            lockedLatch2.await(2, TimeUnit.SECONDS);
            final AtomicInteger waits2 = new AtomicInteger(0);
            boolean acquiredAfterRelease = ExternalEpubActivity.acquireLockCancelable(
                    releaseLock, new AtomicBoolean(false), () -> {
                        waits2.incrementAndGet();
                        waitingSeen.countDown();
                    }, 20L);
            check("acquireLockCancelable acquires once contention clears", acquiredAfterRelease && waits2.get() >= 1);
            if (acquiredAfterRelease && releaseLock.isHeldByCurrentThread()) releaseLock.unlock();
        } catch (InterruptedException ie) {
            check("Contended release test interrupted", false);
        } finally {
            waitingSeen.countDown();
            try { holder2.join(2000L); } catch (InterruptedException ignored) {}
        }

        // Task 1: Raised caps + streaming spill EPUB transcode (>256KB binary entry)
        check("EpubTranscoder entry cap is 128MB", EpubTranscoder.MAX_ZIP_ENTRY_BYTES == 128L * 1024L * 1024L);
        check("EpubTranscoder total cap is 512MB", EpubTranscoder.MAX_ZIP_TOTAL_BYTES == 512L * 1024L * 1024L);
        try {
            File tmpEpub = File.createTempFile("azath_spill_", ".epub");
            File tmpOut = File.createTempFile("azath_spill_", ".mobi");
            tmpOut.delete();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmpEpub))) {
                zos.putNextEntry(new ZipEntry("mimetype"));
                zos.write("application/epub+zip".getBytes(StandardCharsets.US_ASCII));
                zos.closeEntry();

                zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
                zos.write(("<?xml version=\"1.0\"?><container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                        + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>").getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                zos.putNextEntry(new ZipEntry("OEBPS/content.opf"));
                zos.write(("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                        + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\" unique-identifier=\"uid\">"
                        + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                        + "<dc:title>Spill Test Book</dc:title><dc:creator>Test</dc:creator>"
                        + "<meta name=\"cover\" content=\"cover-img\"/></metadata>"
                        + "<manifest>"
                        + "<item id=\"ch1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                        + "<item id=\"cover-img\" href=\"big.png\" media-type=\"image/png\"/>"
                        + "</manifest><spine><itemref idref=\"ch1\"/></spine></package>").getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                zos.putNextEntry(new ZipEntry("OEBPS/ch1.xhtml"));
                zos.write(("<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><h1>Chapter 1</h1><p>Spill streaming test prose.</p></body></html>").getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                zos.putNextEntry(new ZipEntry("OEBPS/big.png"));
                byte[] bigImg = new byte[400 * 1024];
                Arrays.fill(bigImg, (byte) 0x7A);
                bigImg[0] = (byte) 0x89; bigImg[1] = 'P'; bigImg[2] = 'N'; bigImg[3] = 'G';
                zos.write(bigImg);
                zos.closeEntry();
            }
            EpubTranscoder.transcode(tmpEpub, tmpOut, true);
            byte[] magic = new byte[8];
            try (RandomAccessFile raf = new RandomAccessFile(tmpOut, "r")) {
                raf.seek(60);
                raf.readFully(magic);
            }
            check("Streaming spill EPUB produced valid BOOKMOBI",
                    tmpOut.exists() && tmpOut.length() > 100_000 && "BOOKMOBI".equals(new String(magic, StandardCharsets.US_ASCII)));
            tmpEpub.delete();
            tmpOut.delete();
        } catch (Throwable t) {
            check("Streaming spill EPUB transcode threw: " + t, false);
        }

        // Task 9.1: CoverOverlayView 2048px sample sizing
        check("Cover sample 1200x800 -> 1", CoverOverlayView.computeSampleSize(1200, 800, 2048) == 1);
        check("Cover sample 2048x1024 -> 1", CoverOverlayView.computeSampleSize(2048, 1024, 2048) == 1);
        check("Cover sample 4096x2000 -> 2", CoverOverlayView.computeSampleSize(4096, 2000, 2048) == 2);
        check("Cover sample 5000x3000 -> 4", CoverOverlayView.computeSampleSize(5000, 3000, 2048) == 4);

        // Task 8b + Task 9.2: MetadataEnricher 429/503 Retry-After + SafeHttp 2MB cap & close wrapper
        check("Retry-After header 2s -> 2000ms", MetadataEnricher.parseRetryAfterMs("2", 0) == 2000L);
        check("Retry-After header clamped 999s -> 30000ms", MetadataEnricher.parseRetryAfterMs("999", 0) == 30000L);
        check("Retry-After non-numeric falls back to 1000<<1", MetadataEnricher.parseRetryAfterMs("bad", 1) == 2000L);
        check("SafeHttp MAX_GET_BYTES == 2MB", SafeHttp.MAX_GET_BYTES == 2 * 1024 * 1024);

        try {
            HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            final AtomicInteger hits429 = new AtomicInteger(0);
            final AtomicInteger hits503 = new AtomicInteger(0);
            srv.createContext("/r429", ex -> {
                if (hits429.incrementAndGet() == 1) {
                    ex.getResponseHeaders().add("Retry-After", "1");
                    byte[] b = "rate-limit".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(429, b.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                } else {
                    byte[] b = "{\"docs\":[{\"key\":\"/works/OL1W\"}]}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, b.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                }
            });
            srv.createContext("/r503", ex -> {
                hits503.incrementAndGet();
                byte[] b = "unavailable".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(503, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
            });
            srv.createContext("/ok", ex -> {
                byte[] b = new byte[1024];
                Arrays.fill(b, (byte) 'K');
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
            });
            srv.createContext("/over2mb", ex -> {
                byte[] b = new byte[SafeHttp.MAX_GET_BYTES + 1024];
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
            });
            srv.start();
            try {
                int port = srv.getAddress().getPort();
                String r1 = MetadataEnricher.queryDocsRawJsonUrl("http://127.0.0.1:" + port + "/r429", "AzathTest/1.0");
                check("HTTP 429 + Retry-After retries and succeeds", r1 != null && r1.contains("OL1W") && hits429.get() == 2);
                String r2 = MetadataEnricher.queryDocsRawJsonUrl("http://127.0.0.1:" + port + "/r503", "AzathTest/1.0");
                check("HTTP 503 x3 returns null cleanly", r2 == null && hits503.get() == 3);

                byte[] small = SafeHttp.getBytes("http://127.0.0.1:" + port + "/ok");
                check("SafeHttp.getBytes <= 2MB returns full payload", small.length == 1024);
                boolean blocked = false;
                try {
                    SafeHttp.getBytes("http://127.0.0.1:" + port + "/over2mb");
                } catch (java.io.IOException ioe) {
                    blocked = ioe.getMessage() != null && ioe.getMessage().contains("exceeds");
                }
                check("SafeHttp.getBytes > 2MB throws IOException", blocked);
                byte[] raisedOk = SafeHttp.getBytes(
                        "http://127.0.0.1:" + port + "/over2mb", SafeHttp.OPDS_COVER_MAX_BYTES);
                check("SafeHttp.getBytes(url, 8MB) allows >2MB OPDS cover",
                        raisedOk.length == SafeHttp.MAX_GET_BYTES + 1024);
                boolean customBlocked = false;
                try {
                    SafeHttp.getBytes("http://127.0.0.1:" + port + "/ok", 512L);
                } catch (java.io.IOException ioe) {
                    customBlocked = ioe.getMessage() != null && ioe.getMessage().contains("512");
                }
                check("SafeHttp.getBytes(url, 512) blocks 1024B payload", customBlocked);
                try (InputStream is = SafeHttp.openStream("http://127.0.0.1:" + port + "/ok")) {
                    check("SafeHttp.openStream returns FilterInputStream wrapper",
                            is.getClass().getName().startsWith(SafeHttp.class.getName()) && is.read() == 'K');
                }
            } finally {
                srv.stop(0);
            }
        } catch (Throwable t) {
            check("Mock HttpServer suite threw: " + t, false);
        }
    }

    private static void testRound168Task1Helpers() {
        check("shouldRunLaunchSweep true when online=true & debugDisabled=false",
                MetadataEnricher.shouldRunLaunchSweep(true, false));
        check("shouldRunLaunchSweep false when online=false",
                !MetadataEnricher.shouldRunLaunchSweep(false, false));
        check("shouldRunLaunchSweep false when debugDisabled=true",
                !MetadataEnricher.shouldRunLaunchSweep(true, true));
    }

    private static void testRound168Task2GenreCleanup() {
        // 1. Bukowski "On Writing": personal name + dates dropped, comma subject NOT split, library noise dropped
        List<String> onWritingRaw = Arrays.asList(
                "Bukowski, Charles, 1921-1994",
                "1921-1994",
                "Authorship",
                "Creative writing",
                "Authors, correspondence",
                "Accessible book",
                "Protected DAISY",
                "In library",
                "OverDrive",
                "Large type books",
                "Open Library Staff Picks",
                "Fiction, general",
                "Read",
                "Unread",
                "Calibre"
        );
        List<String> onWritingClean = EpubMetadataExtractor.cleanAndRankGenres(
                onWritingRaw, null, "Charles Bukowski");
        check("On Writing drops Bukowski personal name & dates",
                !onWritingClean.contains("Bukowski, Charles, 1921-1994")
                        && !onWritingClean.contains("1921-1994")
                        && !onWritingClean.contains("Bukowski")
                        && !onWritingClean.contains("Charles"));
        check("On Writing drops Fiction, general and library noise",
                !onWritingClean.contains("Fiction, general")
                        && !onWritingClean.contains("Accessible book")
                        && !onWritingClean.contains("Protected DAISY")
                        && !onWritingClean.contains("OverDrive")
                        && !onWritingClean.contains("Open Library Staff Picks"));
        check("On Writing keeps comma subject unsplit",
                onWritingClean.contains("Authors, correspondence")
                        && onWritingClean.contains("Authorship")
                        && onWritingClean.contains("Creative writing")
                        && !onWritingClean.contains("Authors")
                        && !onWritingClean.contains("correspondence"));
        checkEq("On Writing clean count", "3", String.valueOf(onWritingClean.size()));

        // Round-trip genresToJson <-> parseGenresJson without splitting commas
        String jsonRoundTrip = EpubMetadataExtractor.genresToJson(onWritingClean);
        List<String> parsedBack = EpubMetadataExtractor.parseGenresJson(jsonRoundTrip);
        check("genresToJson preserves comma inside single subject",
                parsedBack.equals(onWritingClean));

        // 2. "Dangling in the Tournefortia": parenthetical stripped & deduped to single "Poetry"
        List<String> danglingRaw = Arrays.asList(
                "Nonfiction",
                "Poetry",
                "American poetry",
                "Poetry (poetic works by one author)",
                "American literature"
        );
        List<String> danglingClean = EpubMetadataExtractor.cleanAndRankGenres(
                danglingRaw, null, "Charles Bukowski");
        checkEq("Dangling parenthetical stripped & deduped to 4 items",
                "4", String.valueOf(danglingClean.size()));
        checkEq("Dangling shortest subject promoted first",
                "Poetry", danglingClean.get(0));

        // 3. Huxley "Brave New World" / "Moksha": cap at 6, prefer shorter & more frequent, strip parens
        List<String> huxleyRaw = Arrays.asList(
                "Huxley, Aldous, 1894-1963",
                "1900-1999",
                "Fiction, general",
                "Very long and overly verbose psychological sociological analysis of utopian society",
                "Moral and ethical aspects of Science",
                "Hallucinogenic drugs and religious experience",
                "Psychological aspects of Hallucinogenic drugs",
                "Science fiction (Future)",
                "Brainwashing",
                "Collected works",
                "Utopias",
                "Fiction",
                "OverDrive",
                "Large type books"
        );
        java.util.Map<String, Integer> freq = new java.util.HashMap<>();
        freq.put("fiction", 12);
        freq.put("science fiction", 8);
        freq.put("utopias", 5);
        freq.put("brainwashing", 2);
        freq.put("collected works", 1);
        freq.put("moral and ethical aspects of science", 1);
        List<String> huxleyClean = EpubMetadataExtractor.cleanAndRankGenres(
                huxleyRaw, freq, "Aldous Huxley");
        checkEq("Huxley capped at 6 genres", "6", String.valueOf(huxleyClean.size()));
        checkEq("Huxley top genre by freq+length is Fiction", "Fiction", huxleyClean.get(0));
        checkEq("Huxley second genre strips paren to Science fiction", "Science fiction", huxleyClean.get(1));
        check("Huxley verbose subject evicted by cap=6",
                !huxleyClean.contains("Very long and overly verbose psychological sociological analysis of utopian society"));

        // 4. One-time idempotent DB migration logic (FolioMetadataDb.computeMigratedGenres)
        List<FolioMetadataDb.GenreMigrationRow> rows = Arrays.asList(
                new FolioMetadataDb.GenreMigrationRow(
                        1L, "Charles Bukowski",
                        "Nonfiction, Poetry, American poetry, Poetry (poetic works by one author), American literature",
                        "[\"Nonfiction\",\"Poetry\",\"American poetry\",\"Poetry (poetic works by one author)\",\"American literature\"]"),
                new FolioMetadataDb.GenreMigrationRow(
                        2L, "Charles Bukowski",
                        "Bukowski, charles, 1921-1994, Authorship, Creative writing, Authors, correspondence",
                        "[\"Bukowski\",\"charles\",\"1921-1994\",\"Authorship\",\"Creative writing\",\"Authors\",\"correspondence\"]"),
                new FolioMetadataDb.GenreMigrationRow(
                        8L, "Aldous Huxley",
                        "Fiction, general",
                        "[\"Fiction\",\"general\"]"),
                new FolioMetadataDb.GenreMigrationRow(
                        4L, "Aldous Huxley",
                        "Utopias, Brainwashing, Moral and ethical aspects of Science, Fiction, Science and state",
                        "[\"Utopias\",\"Brainwashing\",\"Moral and ethical aspects of Science\",\"Fiction\",\"Science and state\"]")
        );
        java.util.Map<Long, List<String>> migrated1 = FolioMetadataDb.computeMigratedGenres(rows);
        check("Migration fixes Dangling duplicate Poetry",
                migrated1.get(1L).size() == 4 && migrated1.get(1L).contains("Poetry"));
        check("Migration removes legacy split Bukowski/charles/1921-1994 and rejoins Authors, correspondence",
                !migrated1.get(2L).contains("Bukowski")
                        && !migrated1.get(2L).contains("charles")
                        && !migrated1.get(2L).contains("1921-1994")
                        && migrated1.get(2L).contains("Authors, correspondence")
                        && migrated1.get(2L).contains("Authorship"));
        check("Migration drops general on Eyeless In Gaza",
                migrated1.get(8L).equals(Collections.singletonList("Fiction")));

        // Verify idempotency: running migration again over migrated output changes nothing
        List<FolioMetadataDb.GenreMigrationRow> secondPassInput = new ArrayList<>();
        for (FolioMetadataDb.GenreMigrationRow r : rows) {
            List<String> g = migrated1.get(r.id);
            secondPassInput.add(new FolioMetadataDb.GenreMigrationRow(
                    r.id, r.author,
                    EpubMetadataExtractor.joinGenresForDisplay(g),
                    EpubMetadataExtractor.genresToJson(g)));
        }
        java.util.Map<Long, List<String>> migrated2 = FolioMetadataDb.computeMigratedGenres(secondPassInput);
        check("Genre migration is idempotent across re-runs",
                migrated1.equals(migrated2));
    }

    private static void testRound168Task3TimeoutAndSubtitle() {
        checkEq("computeConversionTimeoutSec(0) -> 120", "120",
                String.valueOf(ExternalEpubActivity.computeConversionTimeoutSec(0L)));
        checkEq("computeConversionTimeoutSec(1MB) -> 120 clamp", "120",
                String.valueOf(ExternalEpubActivity.computeConversionTimeoutSec(1024L * 1024L)));
        checkEq("computeConversionTimeoutSec(40MB) -> 120", "120",
                String.valueOf(ExternalEpubActivity.computeConversionTimeoutSec(40L * 1024L * 1024L)));
        checkEq("computeConversionTimeoutSec(159MB) -> 299", "299",
                String.valueOf(ExternalEpubActivity.computeConversionTimeoutSec(159L * 1024L * 1024L)));
        checkEq("computeConversionTimeoutSec(500MB) -> 600 cap", "600",
                String.valueOf(ExternalEpubActivity.computeConversionTimeoutSec(500L * 1024L * 1024L)));
        checkEq("formatConversionSubtitle(159MB)",
                "Converting 159 MB EPUB (up to ~5m)...",
                ExternalEpubActivity.formatConversionSubtitle(159L * 1024L * 1024L, true));
    }

    private static void testRound168Task4ReconcileSummary() {
        checkEq("formatReconcileSummary exact format",
                "reconcileLibrary complete: activeKfx=35 db_deleted=1 backfilled=2 cache_pruned=3 part_cleaned=4 once_swept=5",
                AzathLibrarySync.formatReconcileSummary(35, 1, 2, 3, 4, 5));
        check("shouldBlockAutoEpubCrawl blocks raw .epub in /sdcard/kindle/",
                AzathLibrarySync.shouldBlockAutoEpubCrawl(new File("/sdcard/kindle/Pride_and_Prejudice_1342.epub")));
        check("shouldBlockAutoEpubCrawl allows .kfx in /sdcard/kindle/",
                !AzathLibrarySync.shouldBlockAutoEpubCrawl(new File("/sdcard/kindle/Point_Counter_Point_FOLIO_F806A2F54FD4.kfx")));
    }

    private static void testRound168Task6StandardEbooksUrlNormalization() {
        String plain = "https://standardebooks.org/ebooks/anton-chekhov/ivanov/constance-garnett/downloads/anton-chekhov_ivanov_constance-garnett.epub";
        checkEq("Appends ?source=download when missing",
                plain + "?source=download",
                FolioWebBrowserDialog.normalizeDownloadUrl(plain));
        checkEq("Does not duplicate ?source=download",
                plain + "?source=download",
                FolioWebBrowserDialog.normalizeDownloadUrl(plain + "?source=download"));
        checkEq("Preserves existing query params and appends &source=download",
                plain + "?ref=opds&source=download",
                FolioWebBrowserDialog.normalizeDownloadUrl(plain + "?ref=opds"));
        checkEq("Does not duplicate source=download alongside existing query params",
                plain + "?ref=opds&source=download",
                FolioWebBrowserDialog.normalizeDownloadUrl(plain + "?ref=opds&source=download"));
        checkEq("Handles empty trailing ? and preserves #fragment",
                plain + "?source=download#dl",
                FolioWebBrowserDialog.normalizeDownloadUrl(plain + "?#dl"));
        checkEq("Leaves standardebooks HTML page URL unchanged",
                "https://standardebooks.org/ebooks/anton-chekhov/ivanov",
                FolioWebBrowserDialog.normalizeDownloadUrl("https://standardebooks.org/ebooks/anton-chekhov/ivanov"));
        checkEq("Leaves non-standardebooks EPUB URL unchanged",
                "http://aleph.gutenberg.org/cache/epub/174/pg174-images.epub",
                FolioWebBrowserDialog.normalizeDownloadUrl("http://aleph.gutenberg.org/cache/epub/174/pg174-images.epub"));
    }

    private static void applyOrderPlanToSimTable(
            List<FolioMetadataDb.OrderRow> table,
            String id, String key, boolean reversed,
            List<Long> assignedOut) {
        FolioMetadataDb.OrderPlan plan = FolioMetadataDb.planOrderInsertion(table, key, reversed);
        for (int i = 0; i < table.size(); i++) {
            FolioMetadataDb.OrderRow r = table.get(i);
            Long upd = plan.updatedNeighborOrders.get(r.id);
            if (upd != null) {
                table.set(i, new FolioMetadataDb.OrderRow(r.id, r.sortKey, upd.longValue()));
            }
        }
        table.add(new FolioMetadataDb.OrderRow(id, key, plan.assignedOrder));
        assignedOut.add(plan.assignedOrder);
    }

    private static long orderForId(List<FolioMetadataDb.OrderRow> table, String id) {
        for (FolioMetadataDb.OrderRow r : table) {
            if (id.equals(r.id)) return r.orderValue;
        }
        return -1L;
    }

    private static void testRound168Task8OrderInterpolation() {
        // 1. Standard gap: insert 5 books between the same two neighbors (Moby and Odyssey)
        List<FolioMetadataDb.OrderRow> wide = new ArrayList<>();
        wide.add(new FolioMetadataDb.OrderRow("PREV", "moby", 1_000_000L));
        wide.add(new FolioMetadataDb.OrderRow("NEXT", "odyssey", 2_000_000L));
        List<Long> wideAssigned = new ArrayList<>();
        String[] keys = new String[] { "n1", "n2", "n3", "n4", "n5" };
        for (int i = 0; i < 5; i++) {
            applyOrderPlanToSimTable(wide, "B" + i, keys[i], false, wideAssigned);
        }
        Set<Long> wideSeen = new HashSet<>(wideAssigned);
        boolean wideStrictlyInc = wideAssigned.size() == 5 && wideSeen.size() == 5;
        for (int i = 0; i < wideAssigned.size(); i++) {
            long v = wideAssigned.get(i);
            if (!(v > orderForId(wide, "PREV") && v < orderForId(wide, "NEXT"))) {
                wideStrictlyInc = false;
            }
            if (i > 0 && !(wideAssigned.get(i) > wideAssigned.get(i - 1))) {
                wideStrictlyInc = false;
            }
        }
        check("Wide gap: 5 inserts unique, strictly increasing, strictly inside (prev, next)", wideStrictlyInc);

        // 2. Tied sortKeys ("middle" x5) also remain strictly increasing & unique
        List<FolioMetadataDb.OrderRow> tied = new ArrayList<>();
        tied.add(new FolioMetadataDb.OrderRow("PREV", "alpha", 1_000L));
        tied.add(new FolioMetadataDb.OrderRow("NEXT", "zeta", 2_000L));
        List<Long> tiedAssigned = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            applyOrderPlanToSimTable(tied, "T" + i, "middle", false, tiedAssigned);
        }
        boolean tiedOk = new HashSet<>(tiedAssigned).size() == 5;
        for (int i = 0; i < tiedAssigned.size(); i++) {
            long v = tiedAssigned.get(i);
            if (!(v > orderForId(tied, "PREV") && v < orderForId(tied, "NEXT"))) tiedOk = false;
            if (i > 0 && !(tiedAssigned.get(i) > tiedAssigned.get(i - 1))) tiedOk = false;
        }
        check("Tied sort keys: 5 inserts unique, strictly increasing, strictly inside (prev, next)", tiedOk);

        // 3. Tight gap (next - prev == 1: prev=100, next=101 surrounded by outer bounds 10 and 10_000)
        List<FolioMetadataDb.OrderRow> tight = new ArrayList<>();
        tight.add(new FolioMetadataDb.OrderRow("OUT_L", "aardvark", 10L));
        tight.add(new FolioMetadataDb.OrderRow("PREV", "moby", 100L));
        tight.add(new FolioMetadataDb.OrderRow("NEXT", "odyssey", 101L));
        tight.add(new FolioMetadataDb.OrderRow("OUT_R", "zuleika", 10_000L));
        List<Long> tightAssigned = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            applyOrderPlanToSimTable(tight, "TG" + i, keys[i], false, tightAssigned);
        }
        long tightPrev = orderForId(tight, "PREV");
        long tightNext = orderForId(tight, "NEXT");
        boolean tightOk = new HashSet<>(tightAssigned).size() == 5
                && orderForId(tight, "OUT_L") < tightPrev
                && tightNext < orderForId(tight, "OUT_R");
        for (int i = 0; i < tightAssigned.size(); i++) {
            long v = tightAssigned.get(i);
            if (!(v > tightPrev && v < tightNext)) tightOk = false;
            if (i > 0 && !(tightAssigned.get(i) > tightAssigned.get(i - 1))) tightOk = false;
        }
        check("Tight gap (100, 101): re-spread keeps all 5 inserts unique & strictly between prev & next", tightOk);

        // 4. Minimal 2-row tight gap [100, 101] with no outer neighbors + reversed AUTHOR_ORDER_REVERSED check
        List<FolioMetadataDb.OrderRow> twoOnly = new ArrayList<>();
        twoOnly.add(new FolioMetadataDb.OrderRow("PREV", "zed", 100L));
        twoOnly.add(new FolioMetadataDb.OrderRow("NEXT", "alpha", 101L));
        List<Long> revAssigned = new ArrayList<>();
        String[] revKeys = new String[] { "middle5", "middle4", "middle3", "middle2", "middle1" };
        for (int i = 0; i < 5; i++) {
            applyOrderPlanToSimTable(twoOnly, "R" + i, revKeys[i], true, revAssigned);
        }
        long revPrev = orderForId(twoOnly, "PREV");
        long revNext = orderForId(twoOnly, "NEXT");
        boolean revOk = new HashSet<>(revAssigned).size() == 5;
        for (int i = 0; i < revAssigned.size(); i++) {
            long v = revAssigned.get(i);
            if (!(v > revPrev && v < revNext)) revOk = false;
            if (i > 0 && !(revAssigned.get(i) > revAssigned.get(i - 1))) revOk = false;
        }
        check("Reversed 2-row tight gap (100, 101): 5 inserts unique & strictly ordered", revOk);
    }

    private static FolioMetadataDb.BookRecord makeSweepRec(
            String key, String genresCsv, String olKey, long attemptedAt, String status) {
        FolioMetadataDb.BookRecord r = new FolioMetadataDb.BookRecord();
        r.bookKey = key;
        r.kfxPath = "/sdcard/kindle/" + key + ".kfx";
        r.genres = genresCsv != null ? genresCsv : "";
        r.openLibraryKey = olKey != null ? olKey : "";
        r.enrichAttemptedAt = attemptedAt;
        r.enrichStatus = status != null ? status : "";
        return r;
    }

    private static void testRound169Task2SweepSelection() {
        long dayMs = 86_400_000L;
        long now = 1_800_000_000_000L;
        List<FolioMetadataDb.BookRecord> pool = new ArrayList<>();
        pool.add(makeSweepRec("K_COMPLETE", "Fiction", "/works/OL1W", 0L, ""));
        pool.add(makeSweepRec("K_NEVER", "", "", 0L, ""));
        pool.add(makeSweepRec("K_NOMATCH_10D", "", "", now - 10L * dayMs, MetadataEnricher.ENRICH_STATUS_NO_MATCH));
        pool.add(makeSweepRec("K_NOMATCH_20D", "", "", now - 20L * dayMs, MetadataEnricher.ENRICH_STATUS_NO_MATCH));
        pool.add(makeSweepRec("K_NOMATCH_31D", "", "", now - 31L * dayMs, MetadataEnricher.ENRICH_STATUS_NO_MATCH));
        pool.add(makeSweepRec("K_ERR_5D", "", "", now - 5L * dayMs, MetadataEnricher.ENRICH_STATUS_ERROR));
        pool.add(makeSweepRec("K_ERR_15D", "", "", now - 15L * dayMs, MetadataEnricher.ENRICH_STATUS_ERROR));
        pool.add(makeSweepRec("K_MATCH_OLD_PARTIAL", "", "/works/OL2W", now - 15L * dayMs, MetadataEnricher.ENRICH_STATUS_MATCHED));
        pool.add(makeSweepRec("K_EXTRA1", "", "", 0L, ""));
        pool.add(makeSweepRec("K_EXTRA2", "", "", 0L, ""));
        pool.add(makeSweepRec("K_EXTRA3", "", "", 0L, ""));
        pool.add(makeSweepRec("K_EXTRA4", "", "", 0L, ""));

        List<FolioMetadataDb.BookRecord> launchPicked = MetadataEnricher.selectBooksForSweep(
                pool, now, MetadataEnricher.LAUNCH_SWEEP_MAX_BOOKS, false);
        checkEq("Launch sweep caps at 5 books", "5", String.valueOf(launchPicked.size()));
        Set<String> pickedKeys = new HashSet<>();
        for (FolioMetadataDb.BookRecord r : launchPicked) pickedKeys.add(r.bookKey);
        check("Complete book skipped", !pickedKeys.contains("K_COMPLETE"));
        check("Never-attempted book selected", pickedKeys.contains("K_NEVER"));
        check("no_match within 14d skipped", !pickedKeys.contains("K_NOMATCH_10D"));
        check("no_match within 30d (20d) still skipped", !pickedKeys.contains("K_NOMATCH_20D"));
        check("no_match >= 30d (31d) eligible", pickedKeys.contains("K_NOMATCH_31D"));
        check("error within 14d (5d) skipped", !pickedKeys.contains("K_ERR_5D"));
        check("error >= 14d (15d) eligible", pickedKeys.contains("K_ERR_15D"));
        check("old partial match >= 14d eligible", pickedKeys.contains("K_MATCH_OLD_PARTIAL"));

        // Enrich now bypasses age limit and returns all 11 incomplete books
        List<FolioMetadataDb.BookRecord> enrichNowPicked = MetadataEnricher.selectBooksForSweep(
                pool, now, Integer.MAX_VALUE, true);
        checkEq("Enrich now (bypassAgeLimit=true) picks all 11 incomplete books",
                "11", String.valueOf(enrichNowPicked.size()));

        // Verify Constants match spec cleanly
        checkEq("DB_VERSION bumped to 3", "3", String.valueOf(FolioMetadataDb.DB_VERSION));
        checkEq("Launch sweep delay is 60s", "60000", String.valueOf(MetadataEnricher.LAUNCH_SWEEP_DELAY_MS));
        checkEq("Launch sweep max books is 5", "5", String.valueOf(MetadataEnricher.LAUNCH_SWEEP_MAX_BOOKS));
    }

    private static void testRound169Task4RawKindleEpubDiscovery() {
        checkEq("Single raw EPUB row label",
                "1 raw EPUB found in the Kindle folder — Import",
                AzathLibrarySync.formatRawKindleEpubRowTitle(1));
        checkEq("Multiple raw EPUBs row label",
                "3 raw EPUBs found in the Kindle folder — Import",
                AzathLibrarySync.formatRawKindleEpubRowTitle(3));

        java.io.File tmpDir = null;
        try {
            tmpDir = java.nio.file.Files.createTempDirectory("azath_raw_epub_test").toFile();
            java.io.File a = new java.io.File(tmpDir, "alpha.epub");
            java.io.File b = new java.io.File(tmpDir, "beta.epub");
            java.io.File hidden = new java.io.File(tmpDir, ".hidden.epub");
            java.io.File tiny = new java.io.File(tmpDir, "tiny.epub");
            java.io.File kfx = new java.io.File(tmpDir, "already.kfx");
            byte[] payload = new byte[512];
            java.nio.file.Files.write(a.toPath(), payload);
            java.nio.file.Files.write(b.toPath(), payload);
            java.nio.file.Files.write(hidden.toPath(), payload);
            java.nio.file.Files.write(tiny.toPath(), new byte[10]);
            java.nio.file.Files.write(kfx.toPath(), payload);

            List<java.io.File> raw = AzathLibrarySync.listRawEpubsInDir(tmpDir);
            checkEq("listRawEpubsInDir skips hidden/tiny/kfx and returns 2", "2", String.valueOf(raw.size()));

            FolioMetadataDb.BookRecord importedRec = new FolioMetadataDb.BookRecord();
            importedRec.bookKey = "FOLIO_AAA";
            importedRec.sourceName = "alpha.epub";
            importedRec.sourceSize = 512L;
            importedRec.kfxPath = "/sdcard/kindle/Alpha_FOLIO_AAA.kfx";

            Set<String> activeLower = new HashSet<>(Arrays.asList("alpha_folio_aaa.kfx", "already.kfx"));
            Set<String> existingPaths = new HashSet<>(Collections.singletonList("/sdcard/kindle/Alpha_FOLIO_AAA.kfx"));
            List<java.io.File> pending = AzathLibrarySync.filterUnimportedRawEpubs(
                    raw, Collections.singletonList(importedRec), activeLower, existingPaths);
            checkEq("Already-imported alpha.epub filtered out, beta.epub stays pending",
                    "1", String.valueOf(pending.size()));
            checkEq("Pending file is beta.epub", "beta.epub", pending.get(0).getName());
        } catch (Exception e) {
            check("Task 4 raw EPUB discovery test threw: " + e, false);
        } finally {
            if (tmpDir != null) {
                java.io.File[] fs = tmpDir.listFiles();
                if (fs != null) for (java.io.File f : fs) f.delete();
                tmpDir.delete();
            }
        }
    }

    private static void testRound169Task5AuthorMatches() {
        check("authorMatches rejects John Smith vs John Doe (shared first name only)",
                !MetadataEnricher.authorMatches("John Smith", "John Doe"));
        check("authorMatches accepts Smith, John vs John Smith",
                MetadataEnricher.authorMatches("Smith, John", "John Smith"));
        check("authorMatches accepts J. R. R. Tolkien vs J.R.R. Tolkien",
                MetadataEnricher.authorMatches("J. R. R. Tolkien", "J.R.R. Tolkien"));
        check("authorMatches accepts Tolkien, J. R. R. vs J.R.R. Tolkien",
                MetadataEnricher.authorMatches("Tolkien, J. R. R.", "J.R.R. Tolkien"));
        check("authorMatches accepts generational suffix Martin Luther King, Jr. vs King, Martin Luther",
                MetadataEnricher.authorMatches("Martin Luther King, Jr.", "King, Martin Luther"));
        check("authorMatches rejects same-title different-surname in isAcceptableMatch",
                !MetadataEnricher.isAcceptableMatch(
                        "Collected Poems", "John Smith", "",
                        "Collected Poems", "John Doe", ""));
    }

    private static void testRound169Task6PersonalNameAndGeographicSubjects() {
        String[] kept = new String[] {
                "Africa, East",
                "Philosophy, Modern",
                "Fiction, American",
                "Science fiction, American",
                "Europe, Eastern"
        };
        for (String h : kept) {
            check("isPersonalNameSubject keeps LCSH heading: " + h,
                    !EpubMetadataExtractor.isPersonalNameSubject(h));
        }

        check("isPersonalNameSubject drops Bukowski, Charles, 1921-1994",
                EpubMetadataExtractor.isPersonalNameSubject("Bukowski, Charles, 1921-1994"));
        check("isPersonalNameSubject drops Huxley, Aldous",
                EpubMetadataExtractor.isPersonalNameSubject("Huxley, Aldous"));

        List<String> cleaned = EpubMetadataExtractor.cleanAndRankGenres(
                Arrays.asList(
                        "Africa, East",
                        "Philosophy, Modern",
                        "Fiction, American",
                        "Science fiction, American",
                        "Europe, Eastern",
                        "Bukowski, Charles, 1921-1994",
                        "Huxley, Aldous"
                ), null, "Aldous Huxley");
        check("cleanAndRankGenres retains all 5 topical/geographic LCSH headings and drops both personal names",
                cleaned.contains("Africa, East")
                        && cleaned.contains("Philosophy, Modern")
                        && cleaned.contains("Fiction, American")
                        && cleaned.contains("Science fiction, American")
                        && cleaned.contains("Europe, Eastern")
                        && !cleaned.contains("Bukowski, Charles, 1921-1994")
                        && !cleaned.contains("Huxley, Aldous"));
    }

    private static void testRound169Task7DebugSwitchMigration() {
        check("PREFS_UI uses folio_ui_prefs",
                "folio_ui_prefs".equals(MetadataEnricher.PREFS_UI));
        check("launch sweep pref key matches debug_disable_launch_sweep",
                "debug_disable_launch_sweep".equals(MetadataEnricher.KEY_DEBUG_DISABLE_LAUNCH_SWEEP));
        check("online enrichment pref key matches debug_disable_online_enrichment",
                "debug_disable_online_enrichment".equals(MetadataEnricher.KEY_DEBUG_DISABLE_ONLINE_ENRICHMENT));
        check("diag threads pref key matches debug_diag_threads",
                "debug_diag_threads".equals(MetadataEnricher.KEY_DEBUG_DIAG_THREADS));

        check("resolveDebugFlag false+false=false", !MetadataEnricher.resolveDebugFlag(false, false));
        check("resolveDebugFlag true+false=true", MetadataEnricher.resolveDebugFlag(true, false));
        check("resolveDebugFlag false+true=true", MetadataEnricher.resolveDebugFlag(false, true));
        check("resolveDebugFlag true+true=true", MetadataEnricher.resolveDebugFlag(true, true));

        check("resolveOnlineEnrichmentEnabled allowed when all clear",
                MetadataEnricher.resolveOnlineEnrichmentEnabled(true, false, false));
        check("resolveOnlineEnrichmentEnabled blocked by pref off",
                !MetadataEnricher.resolveOnlineEnrichmentEnabled(false, false, false));
        check("resolveOnlineEnrichmentEnabled blocked by debug pref",
                !MetadataEnricher.resolveOnlineEnrichmentEnabled(true, true, false));
        check("resolveOnlineEnrichmentEnabled blocked by files/debug override",
                !MetadataEnricher.resolveOnlineEnrichmentEnabled(true, false, true));

        java.io.File tmpFilesDir = null;
        try {
            tmpFilesDir = java.nio.file.Files.createTempDirectory("azath_r169_t7").toFile();
            java.io.File sweepFile = MetadataEnricher.getAppPrivateDebugFile(
                    tmpFilesDir, MetadataEnricher.DEBUG_FILE_DISABLE_LAUNCH_SWEEP);
            java.io.File enrichFile = MetadataEnricher.getAppPrivateDebugFile(
                    tmpFilesDir, MetadataEnricher.DEBUG_FILE_DISABLE_ONLINE_ENRICHMENT);
            java.io.File diagFile = MetadataEnricher.getAppPrivateDebugFile(
                    tmpFilesDir, MetadataEnricher.DEBUG_FILE_DIAG_THREADS);

            check("sweep debug file resolves under debug/",
                    sweepFile != null && sweepFile.getPath().endsWith("debug" + java.io.File.separator + "disable_launch_sweep"));
            check("enrich debug file resolves under debug/",
                    enrichFile != null && enrichFile.getPath().endsWith("debug" + java.io.File.separator + "disable_online_enrichment"));
            check("diag debug file resolves under debug/",
                    diagFile != null && diagFile.getPath().endsWith("debug" + java.io.File.separator + "diag_threads"));

            check("resolveDebugSwitch initially false",
                    !MetadataEnricher.resolveDebugSwitch(false, tmpFilesDir, MetadataEnricher.DEBUG_FILE_DISABLE_LAUNCH_SWEEP));
            check("resolveDebugSwitch true via pref",
                    MetadataEnricher.resolveDebugSwitch(true, tmpFilesDir, MetadataEnricher.DEBUG_FILE_DISABLE_LAUNCH_SWEEP));

            java.io.File debugDir = sweepFile.getParentFile();
            if (debugDir != null) debugDir.mkdirs();
            sweepFile.createNewFile();
            enrichFile.createNewFile();
            diagFile.createNewFile();

            check("resolveDebugSwitch true via files/debug/disable_launch_sweep",
                    MetadataEnricher.resolveDebugSwitch(false, tmpFilesDir, MetadataEnricher.DEBUG_FILE_DISABLE_LAUNCH_SWEEP));
            check("resolveOnlineEnrichmentEnabled false via files/debug/disable_online_enrichment",
                    !MetadataEnricher.resolveOnlineEnrichmentEnabled(
                            true, false, MetadataEnricher.isAppPrivateDebugFileActive(tmpFilesDir, MetadataEnricher.DEBUG_FILE_DISABLE_ONLINE_ENRICHMENT)));
            check("resolveDebugSwitch true via files/debug/diag_threads",
                    MetadataEnricher.resolveDebugSwitch(false, tmpFilesDir, MetadataEnricher.DEBUG_FILE_DIAG_THREADS));

            diagFile.delete();
            check("resolveDebugSwitch returns false after deleting files/debug/diag_threads",
                    !MetadataEnricher.resolveDebugSwitch(false, tmpFilesDir, MetadataEnricher.DEBUG_FILE_DIAG_THREADS));
        } catch (Exception e) {
            check("debug dir test threw no exception: " + e.getMessage(), false);
        } finally {
            if (tmpFilesDir != null) {
                java.io.File debugDir = new java.io.File(tmpFilesDir, MetadataEnricher.DEBUG_SUBDIR);
                java.io.File[] children = debugDir.listFiles();
                if (children != null) {
                    for (java.io.File c : children) c.delete();
                }
                debugDir.delete();
                tmpFilesDir.delete();
            }
        }
    }

    private static void testRound170Task1DiacriticsAndNonLatin() {
        checkEq("normalizeAuthorKey folds Gabriel García Márquez to ASCII",
                "gabriel garcia marquez",
                MetadataEnricher.normalizeAuthorKey("Gabriel García Márquez"));
        checkEq("normalizeTitle folds Les Misérables to ASCII",
                "les miserables",
                MetadataEnricher.normalizeTitle("Les Misérables"));

        check("authorMatches matches Gabriel García Márquez vs Gabriel Garcia Marquez",
                MetadataEnricher.authorMatches("Gabriel García Márquez", "Gabriel Garcia Marquez"));
        check("authorMatches matches inverted García Márquez, Gabriel vs Gabriel Garcia Marquez",
                MetadataEnricher.authorMatches("García Márquez, Gabriel", "Gabriel Garcia Marquez"));
        check("authorMatches matches Charlotte Brontë vs Charlotte Bronte",
                MetadataEnricher.authorMatches("Charlotte Brontë", "Charlotte Bronte"));
        check("isTitleMatch matches Les Misérables vs Les Miserables",
                MetadataEnricher.isTitleMatch("Les Misérables", "Les Miserables"));
        check("isAcceptableMatch accepts accented title/author against ASCII OpenLibrary metadata",
                MetadataEnricher.isAcceptableMatch(
                        "One Hundred Years of Solitude", "Gabriel García Márquez", "",
                        "One Hundred Years of Solitude", "Gabriel Garcia Marquez", ""));

        checkEq("non-Latin Amharic author normalizes safely to empty ASCII key",
                "", MetadataEnricher.normalizeAuthorKey("ሐዲስ ዓለማየሁ"));
        checkEq("non-Latin Amharic title normalizes safely to empty ASCII key",
                "", MetadataEnricher.normalizeTitle("ፍቅር እስከ መቃብር"));
        check("non-Latin Amharic author does not falsely match self or English",
                !MetadataEnricher.authorMatches("ሐዲስ ዓለማየሁ", "ሐዲስ ዓለማየሁ")
                        && !MetadataEnricher.authorMatches("ሐዲስ ዓለማየሁ", "Haddis Alemayehu"));
        check("non-Latin Amharic title does not falsely match self or English",
                !MetadataEnricher.isTitleMatch("ፍቅር እስከ መቃብር", "ፍቅር እስከ መቃብር")
                        && !MetadataEnricher.isTitleMatch("ፍቅር እስከ መቃብር", "Love Until the Grave"));
        check("isAcceptableMatch safely rejects non-Latin author/title without crashing",
                !MetadataEnricher.isAcceptableMatch(
                        "ፍቅር እስከ መቃብር", "ሐዲስ ዓለማየሁ", "",
                        "ፍቅር እስከ መቃብር", "ሐዲስ ዓለማየሁ", ""));
    }

    private static void testRound170Task3CrashResilience() {
        long now = 1_796_000_000_000L;
        String kfx = "/sdcard/kindle/The_Time_Machine_FOLIO_E27F560AC86A.kfx";
        String title = "The Time Machine";

        check("isQualifyingNativeCrash accepts REASON_CRASH_NATIVE within 5 min",
                AzathLibrarySync.isQualifyingNativeCrash(
                        AzathLibrarySync.REASON_CRASH_NATIVE_CODE, now - 60_000L, now, 0L, kfx, title));
        check("isQualifyingNativeCrash rejects non-native exit reason",
                !AzathLibrarySync.isQualifyingNativeCrash(1, now - 60_000L, now, 0L, kfx, title));
        check("isQualifyingNativeCrash rejects native crash older than 5 min",
                !AzathLibrarySync.isQualifyingNativeCrash(
                        AzathLibrarySync.REASON_CRASH_NATIVE_CODE, now - 300_001L, now, 0L, kfx, title));
        check("isQualifyingNativeCrash rejects already-cleared crash timestamp",
                !AzathLibrarySync.isQualifyingNativeCrash(
                        AzathLibrarySync.REASON_CRASH_NATIVE_CODE, now - 60_000L, now, now - 60_000L, kfx, title));
        check("isQualifyingNativeCrash rejects future crash timestamp",
                !AzathLibrarySync.isQualifyingNativeCrash(
                        AzathLibrarySync.REASON_CRASH_NATIVE_CODE, now + 10_000L, now, 0L, kfx, title));
        check("isQualifyingNativeCrash rejects empty path or title",
                !AzathLibrarySync.isQualifyingNativeCrash(
                        AzathLibrarySync.REASON_CRASH_NATIVE_CODE, now - 60_000L, now, 0L, "", title)
                        && !AzathLibrarySync.isQualifyingNativeCrash(
                        AzathLibrarySync.REASON_CRASH_NATIVE_CODE, now - 60_000L, now, 0L, kfx, ""));
    }
}
