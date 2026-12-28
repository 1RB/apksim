package dev.apksim.art;

/** Windows Private Working Set counting and fallback parsers must measure the guest JVM honestly. */
public final class StatsTest {
  public static void main(String[] args) {
    String row = "\"java.exe\",\"2040\",\"Console\",\"1\",\"98,304 K\"\r\n";
    check(row, 96);
    check(row.replace("98,304 K", "98\u00a0304 Ko"), 96);
    check(row.replace("2040", "2041"), -1);
    check(row.replace("98,304 K", "N/A"), -1);
    check(row.replace("98,304 K", "0 K"), -1);
    check("INFO: No tasks are running which match the specified criteria.", -1);

    checkBytes("104857600\r\n", 100);
    checkBytes("  52428800 ", 50);
    checkBytes("0", -1);
    checkBytes("", -1);
    checkBytes("error", -1);

    // PSAPI_WORKING_SET_BLOCK: bit 8 (0x100) marks shareable pages (DLLs, CDS, mapped files).
    // 256 private 4 KiB pages = 1 MiB; 768 shared 4 KiB pages = 3 MiB excluded.
    long[] blocks = new long[1024];
    for (int i = 0; i < 256; i++) blocks[i] = 0x0000_1000_0000_0004L; // READWRITE, Shared=0
    for (int i = 256; i < 1024; i++) blocks[i] = 0x0000_2000_0000_0121L; // READONLY, ShareCount=1, Shared=1
    long pws = HostMemory.privatePagesMb(blocks, blocks.length, 4096);
    if (pws != 1) throw new AssertionError("expected 1 MiB private working set, got " + pws);
    if (HostMemory.privatePagesMb(blocks, 0, 4096) != -1) throw new AssertionError("empty blocks");
  }

  private static void check(String output, long expected) {
    long actual = Stats.tasklistMb(output, 2040);
    if (actual != expected) throw new AssertionError(actual + " != " + expected);
  }

  private static void checkBytes(String output, long expected) {
    long actual = Stats.parseBytesMb(output);
    if (actual != expected) throw new AssertionError(actual + " != " + expected);
  }
}
