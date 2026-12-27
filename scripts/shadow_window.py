"""Manual input for shadow comparisons. Only the primary supplies the picture."""
import math
import tempfile


class WindowError(Exception):
    """Local display problem, separate from a failure of either engine."""


def actions(control, directory):
    """Yield one journey step at a time. The caller runs it before the next shot."""
    try:
        import tkinter as tk
    except ImportError:
        raise WindowError("manual mode needs Python with Tk 8.6 or newer") from None
    try:
        root = tk.Tk()
    except tk.TclError:
        raise WindowError("manual mode needs a working display and Tk") from None
    try:
        root.title("apksim shadow • click to tap, drag to swipe")
        root.resizable(False, False)
        root.protocol("WM_DELETE_WINDOW", root.quit)
        screen = tk.Label(root, borderwidth=0, highlightthickness=0, padx=0, pady=0)
        screen.pack()
        toolbar = tk.Frame(root)
        toolbar.pack()
        refresh = object()

        def choose(action):
            nonlocal step
            step = action
            root.quit()

        def point(event):
            return [max(0, min(width - 1, event.x * scale)), max(0, min(height - 1, event.y * scale))]

        def press(event):
            nonlocal start
            start = point(event)

        def release(event):
            if start is None:
                return
            end = point(event)
            if math.dist(start, end) < 5 * scale:
                choose({"do": "tap", "at": start})
            else:
                choose({"do": "swipe", "from": start, "to": end, "ms": 300, "fling": True})

        def submit(event=None):
            text = entry.get()
            if text:
                entry.delete(0, "end")
                choose({"do": "type", "text": text})

        screen.bind("<ButtonPress-1>", press)
        screen.bind("<ButtonRelease-1>", release)
        tk.Button(toolbar, text="Back", command=lambda: choose({"do": "back"})).pack(side="left")
        tk.Button(toolbar, text="Refresh", command=lambda: choose(refresh)).pack(side="left")
        tk.Button(toolbar, text="Finish", command=root.quit).pack(side="left")
        typing = tk.Frame(root)
        typing.pack()
        tk.Label(typing, text="Test text only").pack(side="left")
        entry = tk.Entry(typing, width=16, exportselection=False)
        entry.pack(side="left")
        entry.bind("<Return>", submit)
        tk.Button(typing, text="Type", command=submit).pack(side="left")
        while True:
            with tempfile.NamedTemporaryFile(dir=directory, suffix=".png") as shot:
                if control("shot " + shot.name) != "ok":
                    raise WindowError("could not capture the primary screen")
                image = tk.PhotoImage(master=root, file=shot.name, format="png")
            width, height = image.width(), image.height()
            scale = math.ceil(max(width / root.winfo_screenwidth(), height / (0.85 * root.winfo_screenheight())))
            if scale > 1:
                image = image.subsample(scale)
            screen.configure(image=image)
            start = step = None
            root.mainloop()
            if step is None:
                return
            if step is not refresh:
                yield step
    except tk.TclError:
        raise WindowError("could not display the primary screen with Tk (requires Tk 8.6 or newer)") from None
    finally:
        root.destroy()
