package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.ArrayList;
import java.util.List;

/** Animator sets for properties driven by drawable state. */
final class AnimationSets {
  static final String SET = "Landroid/animation/AnimatorSet;";
  static final String STATES = "Landroid/animation/StateListAnimator;";
  private static final String BUILDER = "Landroid/animation/AnimatorSet$Builder;";
  private static final String ANIMATOR = "Landroid/animation/Animator;";
  private record Rule(int[] spec, Obj animation) {
    boolean matches(int[] states) {
      for (int key : spec) {
        if (key == 0) break;
        boolean found = false;
        for (int state : states) if (state == Math.abs(key)) found = true;
        if (found != (key > 0)) return false;
      }
      return true;
    }
  }

  private final List<Obj> children = new ArrayList<>();
  private final List<Rule> rules = new ArrayList<>();
  private Obj running;
  private boolean sequential;
  private int generation;

  private void start(Vm vm, int index, int turn) {
    if (turn != generation || index >= children.size()) return;
    Obj child = children.get(index);
    vm.call(child, "start", "()V");
    if (index + 1 < children.size()) {
      long duration = (long) vm.call(child, "getDuration", "()J");
      Obj callback = new Obj("Ljava/lang/Runnable;");
      callback.data = new Dynamic.Target() {
        public boolean matches(String key) { return key.equals("run()V"); }
        public Object call(Vm guest, String key, Object[] words) {
          if (turn == generation) {
            vm.call(child, "end", "()V");
            start(vm, index + 1, turn);
          }
          return null;
        }
      };
      vm.framework.loopers.post(child, callback, duration);
    }
  }

  void select(Vm vm, int[] states) {
    Obj animation = null;
    for (Rule rule : rules) if (rule.matches(states)) {
      animation = rule.animation;
      break;
    }
    if (running == animation) return;
    if (running != null) vm.call(running, "cancel", "()V");
    running = animation;
    if (running != null) vm.call(running, "start", "()V");
  }

  static Object invoke(Vm vm, Obj self, String method, Object[] args) {
    if (method.equals("<init>()V")) {
      self.data = new AnimationSets();
      return null;
    }
    AnimationSets set = (AnimationSets) self.data;
    switch (method) {
      case "addState([I" + ANIMATOR + ")V" -> set.rules.add(new Rule(((int[]) args[0]).clone(), (Obj) args[1]));
      case "play(" + ANIMATOR + ")" + BUILDER, "with(" + ANIMATOR + ")" + BUILDER -> {
        set.children.add((Obj) args[0]);
        if (self.type.equals(BUILDER)) return self;
        Obj result = vm.allocate(BUILDER);
        result.data = set;
        return result;
      }
      case "playSequentially([" + ANIMATOR + ")V", "playTogether([" + ANIMATOR + ")V" -> {
        set.sequential = method.startsWith("playSequentially");
        for (Object child : (Object[]) args[0]) set.children.add((Obj) child);
      }
      case "setInterpolator(Landroid/animation/TimeInterpolator;)V" -> {
        for (Obj child : set.children) vm.call(child, "setInterpolator", "(Landroid/animation/TimeInterpolator;)V", args[0]);
      }
      case "start()V", "cancel()V", "end()V" -> {
        int turn = ++set.generation;
        if (set.sequential && method.equals("start()V")) {
          set.start(vm, 0, turn);
          return null;
        }
        String action = method.substring(0, method.indexOf('('));
        for (Obj child : set.children) vm.call(child, action, "()V");
      }
      case "jumpToCurrentState()V" -> {
        if (set.running != null) vm.call(set.running, "end", "()V");
      }
      case "isStarted()Z", "isRunning()Z" -> {
        for (Obj child : set.children) if ((int) vm.call(child, method.substring(0, method.indexOf('(')), "()Z") != 0) return 1;
        return 0;
      }
      default -> throw new UnsupportedOperationException(self.type + "." + method);
    }
    return null;
  }
}
