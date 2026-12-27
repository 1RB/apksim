package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** In-process numeric Parcel operations. No object table, Binder transactions or file descriptors. */
final class ParcelBuffer {
  static final String TYPE = "Landroid/os/Parcel;";
  private static final int LIMIT = 16 << 20;
  private ByteBuffer data = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
  private int position, size;

  private void reserve(int count) {
    if (count < 0 || position > LIMIT - count)
      throw new Vm.Thrown(new IllegalArgumentException("Parcel exceeds 16 MiB"));
    int end = position + count;
    if (end > data.capacity()) {
      int capacity = Math.min(LIMIT, Math.max(end, data.capacity() * 2));
      data = ByteBuffer.wrap(Arrays.copyOf(data.array(), capacity)).order(ByteOrder.LITTLE_ENDIAN);
    }
    size = Math.max(size, end);
  }

  static Object invoke(Obj self, String method, Object[] args) {
    if (method.equals("obtain()Landroid/os/Parcel;")) {
      Obj obj = new Obj(TYPE);
      obj.data = new ParcelBuffer();
      return obj;
    }
    ParcelBuffer p = (ParcelBuffer) self.data;
    switch (method) {
      case "recycle()V" -> self.data = null;
      case "dataPosition()I" -> { return p.position; }
      case "dataSize()I" -> { return Math.max(p.size, p.position); }
      case "dataAvail()I" -> { return Math.max(0, p.size - p.position); }
      case "setDataPosition(I)V" -> {
        if ((int) args[0] < 0) throw new Vm.Thrown(new IllegalArgumentException("negative position"));
        p.position = (int) args[0];
      }
      case "writeInt(I)V" -> {
        p.reserve(4);
        p.data.putInt(p.position, (int) args[0]);
        p.position += 4;
      }
      case "writeLong(J)V" -> {
        p.reserve(8);
        p.data.putLong(p.position, (long) args[0]);
        p.position += 8;
      }
      case "readInt()I" -> {
        if (p.size - p.position < 4) return 0;
        p.position += 4;
        return p.data.getInt(p.position - 4);
      }
      case "readLong()J" -> {
        if (p.size - p.position < 8) return 0L;
        p.position += 8;
        return p.data.getLong(p.position - 8);
      }
      case "appendFrom(Landroid/os/Parcel;II)V" -> {
        ParcelBuffer src = (ParcelBuffer) ((Obj) args[0]).data;
        int start = (int) args[1], count = (int) args[2];
        if (start < 0 || count < 0 || start > src.size - count)
          throw new Vm.Thrown(new IllegalArgumentException("invalid Parcel range"));
        if (count == 0) return null;
        p.reserve(count);
        System.arraycopy(src.data.array(), start, p.data.array(), p.position, count);
        p.position += count;
      }
      default -> throw new UnsupportedOperationException(TYPE + "." + method);
    }
    return null;
  }
}
