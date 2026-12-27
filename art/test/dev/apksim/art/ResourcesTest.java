package dev.apksim.art;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

public final class ResourcesTest {
  public static void main(String[] args) throws IOException {
    Path apk = Files.createTempFile("art-assets-", ".apk");
    try {
      try (var z = new ZipOutputStream(Files.newOutputStream(apk))) {
        for (String name : List.of("assets/sample/file", "assets/sample/sub/file", "elsewhere")) {
          z.putNextEntry(new ZipEntry(name));
          z.write(65);
          z.closeEntry();
        }
      }
      Vm vm = new Vm(List.of(), "test");
      vm.resources.configure(apk, "en-US");
      Object activity = vm.allocate("Landroid/app/Activity;");
      Object assets = vm.call(activity, "getAssets", "()Landroid/content/res/AssetManager;");
      String[] list = (String[]) vm.call(assets, "list", "(Ljava/lang/String;)[Ljava/lang/String;", "sample");
      if (!Arrays.equals(list, new String[]{"file", "sub"})) throw new AssertionError(Arrays.toString(list));
      String open = "(Ljava/lang/String;)Ljava/io/InputStream;";
      Object stream = vm.call(assets, "open", open, "sample/file");
      if (!vm.call(stream, "read", "()I").equals(65) || !vm.call(stream, "read", "()I").equals(-1))
        throw new AssertionError("asset bytes");
      try {
        vm.call(assets, "open", open, "../elsewhere");
        throw new AssertionError("opened an entry outside assets");
      } catch (Vm.Thrown e) {
        if (!(e.value instanceof FileNotFoundException)) throw e;
      }
    } finally {
      Files.delete(apk);
    }
    System.out.println("Asset checks passed");
  }
}
