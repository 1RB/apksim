package dev.apksim.art;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** The same units as Host's stats. Count the entire process, including the interpreter and renderer. */
final class Stats {
  private Stats() {}

  static long cpuMillis() { return ProcessHandle.current().info().totalCpuDuration().map(Duration::toMillis).orElse(0L); }

  static String read(int frames, int classes, long instructions) {
    ProcessHandle self = ProcessHandle.current();
    Runtime rt = Runtime.getRuntime();
    long used = (rt.totalMemory() - rt.freeMemory()) >> 20;
    long cpu = self.info().totalCpuDuration().map(Duration::toMillis).orElse(-1L);
    return "frames=" + frames + " heapUsedMb=" + used + " footprintMb=" + footprintMb(self.pid())
        + " cpuMs=" + cpu + " pid=" + self.pid() + " engine=art classes=" + classes + " instructions=" + instructions;
  }

  // No platform libraries in the standalone jar. Query the OS only on an explicit stats request.
  private static long footprintMb(long pid) {
    String os = System.getProperty("os.name");
    try {
      if (os.equals("Linux")) {
        try (var reader = Files.newBufferedReader(Path.of("/proc/self/status"))) {
          for (String line; (line = reader.readLine()) != null; ) {
            if (line.startsWith("VmRSS:")) return Long.parseLong(line.split("\\s+")[1]) >> 10;
          }
        }
      } else if (os.startsWith("Windows")) {
        Path shell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        String bytes = query(shell.toString(), "-NoProfile", "-NonInteractive", "-Command",
            "[System.Diagnostics.Process]::GetProcessById(" + pid + ").WorkingSet64");
        return Long.parseLong(bytes.trim()) >> 20;
      } else if (os.equals("Mac OS X")) {
        String output = query("/usr/bin/footprint", Long.toString(pid));
        var m = Pattern.compile("Footprint: ([\\d.]+) (KB|MB|GB)").matcher(output);
        if (m.find()) {
          double size = Double.parseDouble(m.group(1));
          return Math.round(switch (m.group(2)) {
            case "KB" -> size / 1024;
            case "GB" -> size * 1024;
            default -> size;
          });
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (IOException | RuntimeException ignored) {
      // Keep stats available when the host denies or cannot report memory use.
    }
    return -1;
  }

  private static String query(String... command) throws IOException, InterruptedException {
    Process p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    // Drain while it runs (footprint can write more than a pipe holds). Bound a stuck helper.
    p.onExit().orTimeout(3, TimeUnit.SECONDS).exceptionally(e -> p.destroyForcibly());
    try (var stream = p.getInputStream()) {
      String out = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      return p.waitFor() == 0 ? out : "";
    } finally {
      if (p.isAlive()) p.destroyForcibly();
    }
  }
}
