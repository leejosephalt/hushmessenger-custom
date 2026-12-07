package app.hushmessenger.extension;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * The menu a long press on a message opens, where Messenger draws it inside the chat (#162, #176). On 587 that's
 * ReactionsBarFragment: its view goes on top of the chat in the chat's own frame, with the emoji row over the pressed
 * message and the actions in a bar across the bottom, and nothing behind it dims or blurs. With Blur behind menus on,
 * everything else in that frame blurs under a light shade, and a sharp copy of the pressed message is drawn on the shade
 * so it stands out the way it does on an iPhone. With Floating message menu on too, the actions go into the card under
 * the message. All of it goes when the menu's view leaves the chat. A menu that isn't laid out the way this expects is
 * left as Messenger drew it.
 */
final class InChatMenu implements ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
    /** How long Litho gets to fill the menu in before it's left as Messenger drew it. */
    static final long WAIT_MS = 1500;
    /** How many frames in a row the emoji row's place has to stay put before it counts as laid out. */
    static final int STILL_FRAMES = 2;
    /** Soft background blur (in dp) and light dim so the highlighted message stands out clearly. */
    static final int SOFT_BLUR_DP = 9;
    static final float LIGHT_DIM = 0.16f;
    static final int SHADE = Color.argb(Math.round(LIGHT_DIM * 255), 0, 0, 0);
    /** Smooth slight enlargement for the held message while reacting. */
    static final float HOLD_SCALE = 1.05f;
    static final long FADE_MS = 200L;

    private final View menu;
    private final FrameLayout chat;
    private final boolean blur;
    private final boolean card;
    private final long deadline;
    /** What this blurred, so exactly that is cleared again. */
    private final List<View> blurred = new ArrayList<>();
    private ViewTreeObserver observer;
    private Lift lift;
    private View floating;
    private boolean waiting = true;
    /** The emoji row and its resting place as the last frame had them, and for how many frames it's been there. */
    private View row;
    private final Rect seen = new Rect();
    private int still;
    /** The emoji row moved up to make room for the card, and where it was moved to. */
    private View raised;
    private float raisedTo;
    /** The menus dressed right now. */
    static final Set<View> up = Collections.newSetFromMap(new WeakHashMap<>());

    private InChatMenu(View menu, FrameLayout chat, boolean blur, boolean card) {
        this.menu = menu;
        this.chat = chat;
        this.blur = blur;
        this.card = card;
        this.deadline = SystemClock.uptimeMillis() + WAIT_MS;
    }

    /** Whether a dressed menu is open in [view]'s window, so what HushMessenger keeps over the chat can make way for it. */
    static boolean isUp(View view) {
        View root = view.getRootView();
        for (View open : up) {
            if (open.isAttachedToWindow() && open.getRootView() == root) return true;
        }
        return false;
    }

    /**
     * Starts watching a menu Messenger just put into the chat. Litho fills it in over the next frames, so the work waits
     * for the frame the emoji row has a settled place on. A menu with no chat around it is shown as a dialog, which
     * MenuBlur.shown(Dialog) takes. Never throws.
     */
    static void shown(View menu) {
        try {
            if (menu == null || !(menu.getParent() instanceof FrameLayout)) return;
            // Always highlight the held message on Android 12+, even if "Blur behind menus" is off.
            boolean highlight = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Settings.running();
            boolean card = FloatingMenu.wanted();
            if (!highlight && !card) return;
            InChatMenu watch = new InChatMenu(menu, (FrameLayout) menu.getParent(), highlight, card);
            watch.observer = menu.getViewTreeObserver();
            watch.observer.addOnPreDrawListener(watch);
            menu.addOnAttachStateChangeListener(watch);
        } catch (Throwable error) {
            Settings.hookFailedPrivately(MenuBlur.KEY, "Couldn't blur behind a message's menu", error);
        }
    }

    /**
     * While waiting, dresses the menu on the frame its emoji row's place has settled on, asking for another frame until
     * then.
     * After that, keeps a row that was moved up where it was moved to.
     */
    @Override public boolean onPreDraw() {
        try {
            if (!waiting) {
                keepRaised();
                return true;
            }
            if (!menu.isAttachedToWindow() || SystemClock.uptimeMillis() > deadline) {
                stop();
                return true;
            }
            if (!settled()) {
                menu.postInvalidateOnAnimation();
                return true;
            }
            waiting = false;
            dress();
            if (raised == null) stop();
            // What went in gets laid out before the first frame that shows it.
            return false;
        } catch (Throwable error) {
            stop();
            undo();
            Settings.hookFailedPrivately(MenuBlur.KEY, "Couldn't blur behind a message's menu", error);
            return true;
        }
    }

    /**
     * Whether the menu is laid out and its emoji row's resting place has stayed put for STILL_FRAMES frames. The slide
     * doesn't count: the row waits under that place for a few frames first, which looks just like having stopped.
     */
    private boolean settled() {
        if (menu.getParent() != chat || menu.getWidth() <= 0 || chat.getWidth() <= 0) return false;
        ViewGroup actions = FloatingMenu.actionBar(menu);
        if (actions == null) return false;
        View panel = FloatingMenu.emojiRow(menu, actions, FloatingMenu.bounds.apply(chat));
        if (panel == null) return false;
        Rect now = FloatingMenu.resting(panel);
        still = panel == row && now.equals(seen) ? still + 1 : 0;
        row = panel;
        seen.set(now);
        return still >= STILL_FRAMES;
    }

    /** Blurs the chat and floats the card. */
    private void dress() {
        up.add(menu);
        float density = chat.getResources().getDisplayMetrics().density;
        if (blur) {
            View[] found = findMessageRow(chat, menu, seen, density);
            View message = found[0];
            View bubble = found[1];
            if (message != null) {
                float radius = Math.round(SOFT_BLUR_DP * density);
                for (int i = 0; i < chat.getChildCount(); i++) {
                    View child = chat.getChildAt(i);
                    if (child == menu) continue;
                    MenuBlur.screenEffect.accept(child, radius);
                    blurred.add(child);
                }
                lift = new Lift(chat.getContext(), message, bubble, card ? null : row);
                chat.addView(lift, chat.indexOfChild(menu),
                    new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
        }
        if (card) {
            // With a lift the message can move up with the emoji row to make room for the card under it.
            floating = FloatingMenu.dress(menu, chat, lift == null ? null : lift::raise, this::raisedBy);
        } else if (lift != null && lift.message != null && row != null) {
            int rise = centerRise(chat, lift.message, row, FloatingMenu.actionBar(menu), density);
            if (rise != 0) {
                lift.raise(rise);
                raisedBy(rise);
            }
        }
    }

    /**
     * Finds the pressed message's full row (and its inner bubble view for left/right alignment).
     * Prefers the RecyclerView's direct child row so the sender's far-left pfp is included.
     */
    private static View[] findMessageRow(FrameLayout chat, View menu, Rect panel, float density) {
        ViewGroup list = findRecyclerView(chat, menu);
        if (list != null) {
            int reachDown = Math.round(110f * density);
            int reachUp = Math.round(24f * density);
            int reachAbove = Math.round(96f * density);
            View primary = null;
            int primaryDist = Integer.MAX_VALUE;
            View overlap = null;
            int overlapArea = 0;
            View above = null;
            int aboveDist = Integer.MAX_VALUE;

            for (int i = 0; i < list.getChildCount(); i++) {
                View child = list.getChildAt(i);
                if (child.getVisibility() != View.VISIBLE) continue;
                Rect box = FloatingMenu.bounds.apply(child);
                if (box.width() <= 0 || box.height() <= 0) continue;

                if (box.top >= panel.bottom - reachUp && box.top <= panel.bottom + reachDown) {
                    int dist = Math.abs(box.top - panel.bottom);
                    if (dist < primaryDist) {
                        primaryDist = dist;
                        primary = child;
                    }
                } else if (box.top < panel.bottom && box.bottom > panel.bottom) {
                    int area = box.width() * box.height();
                    if (area > overlapArea) {
                        overlapArea = area;
                        overlap = child;
                    }
                } else if (box.bottom <= panel.top + reachUp && box.bottom >= panel.top - reachAbove) {
                    int dist = Math.abs(panel.top - box.bottom);
                    if (dist < aboveDist) {
                        aboveDist = dist;
                        above = child;
                    }
                }
            }

            View matchedRow = primary != null ? primary : (overlap != null ? overlap : above);
            if (matchedRow != null) {
                View bubble = findBubbleInRow(matchedRow, panel);
                return new View[] { matchedRow, bubble != null ? bubble : matchedRow };
            }
        }

        View bubble = FloatingMenu.pressed(chat, menu, panel, density);
        View rowView = messageRow(bubble, chat, density);
        return new View[] { rowView, bubble };
    }

    private static ViewGroup findRecyclerView(FrameLayout chat, View menu) {
        int minW = Math.round(chat.getWidth() * 0.8f);
        int minH = Math.round(chat.getHeight() * 0.4f);
        ArrayDeque<View> queue = new ArrayDeque<>();
        for (int i = 0; i < chat.getChildCount(); i++) {
            View c = chat.getChildAt(i);
            if (c != menu) queue.add(c);
        }
        int visited = 0;
        while (!queue.isEmpty() && visited < FloatingMenu.CHAT_SEARCH_LIMIT) {
            View v = queue.poll();
            visited++;
            if (v.getVisibility() != View.VISIBLE) continue;
            if (v instanceof ViewGroup && v.getWidth() >= minW && v.getHeight() >= minH
                    && v.getClass().getName().contains("RecyclerView")) {
                return (ViewGroup) v;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) queue.add(g.getChildAt(i));
            }
        }
        return null;
    }

    private static View findBubbleInRow(View rowView, Rect panel) {
        if (!(rowView instanceof ViewGroup)) return rowView;
        View best = null;
        int bestDist = Integer.MAX_VALUE;
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(rowView);
        int visited = 0;
        while (!queue.isEmpty() && visited < 64) {
            View v = queue.poll();
            visited++;
            if (v != rowView && (v.isClickable() || v.isLongClickable()) && v.getVisibility() == View.VISIBLE) {
                Rect b = FloatingMenu.bounds.apply(v);
                if (b.width() > 0 && b.height() > 0 && b.width() < rowView.getWidth()) {
                    int dist = Math.abs(b.centerX() - panel.centerX()) + Math.abs(b.top - panel.bottom);
                    if (dist < bestDist) {
                        bestDist = dist;
                        best = v;
                    }
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) queue.add(g.getChildAt(i));
            }
        }
        return best;
    }

    /**
     * Walks up from [bubble] to its full message-list row while never picking a direct child
     * of [chat] (which receives the blur RenderEffect) or a scrollable list container.
     */
    private static View messageRow(View bubble, FrameLayout chat, float density) {
        if (bubble == null) return null;
        int minRowWidth = Math.round(chat.getWidth() * 0.85f);
        int maxRowHeight = Math.min(Math.round(chat.getHeight() * 0.75f),
                bubble.getHeight() * 2 + Math.round(64f * density));
        View best = bubble;
        View cur = bubble;
        for (int depth = 0; depth < 8 && cur.getParent() instanceof View; depth++) {
            View parent = (View) cur.getParent();
            if (parent == chat || parent.getParent() == chat) break;
            String cls = parent.getClass().getName();
            if (cls.contains("RecyclerView") || cls.contains("ScrollView") || parent.getHeight() > maxRowHeight) break;
            if (parent.getWidth() >= minRowWidth && parent.getHeight() >= bubble.getHeight()) {
                best = parent;
            }
            cur = parent;
        }
        return best;
    }

    /** Computes a safely clamped vertical shift (positive = up) to center the held message between header and actions. */
    private static int centerRise(FrameLayout chat, View message, View emojiRow, View actions, float density) {
        int[] chatAt = new int[2];
        int[] msgAt = new int[2];
        int[] emojiAt = new int[2];
        chat.getLocationInWindow(chatAt);
        message.getLocationInWindow(msgAt);
        emojiRow.getLocationInWindow(emojiAt);

        int topBound = chatAt[1] + Math.round(80f * density);
        int bottomBound = chatAt[1] + chat.getHeight() - Math.round(96f * density);
        if (actions != null && actions.getHeight() > 0) {
            int[] actAt = new int[2];
            actions.getLocationInWindow(actAt);
            int candidate = actAt[1] - Math.round(12f * density);
            if (candidate > topBound + Math.round(120f * density)) {
                bottomBound = Math.min(bottomBound, candidate);
            }
        }
        if (bottomBound <= topBound + message.getHeight() + Math.round(24f * density)) {
            return 0;
        }

        int targetCenter = (topBound + bottomBound) / 2;
        int msgCenter = msgAt[1] + message.getHeight() / 2;
        int desiredRise = msgCenter - targetCenter;
        int maxUp = Math.max(0, Math.min(emojiAt[1] - topBound, msgAt[1] - topBound));
        int maxDown = Math.max(0, bottomBound - (msgAt[1] + message.getHeight()));
        if (desiredRise > maxUp) desiredRise = maxUp;
        if (desiredRise < -maxDown) desiredRise = -maxDown;
        return desiredRise;
    }

    /** Messenger's own animation of the row can put it back; keep it synced with Lift's glide. */
    private void raisedBy(int by) {
        raised = row;
        raisedTo = -by;
    }

    private void keepRaised() {
        View panel = raised;
        if (panel == null) return;
        float targetY = (!card && lift != null) ? lift.currentTranslationY() : raisedTo;
        if (panel.getTranslationY() != targetY) {
            panel.setTranslationY(targetY);
        }
    }

    private void stop() {
        waiting = false;
        ViewTreeObserver tree = observer != null && observer.isAlive() ? observer : menu.getViewTreeObserver();
        if (tree.isAlive()) tree.removeOnPreDrawListener(this);
    }

    @Override public void onViewAttachedToWindow(View view) {}

    @Override public void onViewDetachedFromWindow(View view) {
        view.removeOnAttachStateChangeListener(this);
        try {
            stop();
            undo();
        } catch (Throwable error) {
            Settings.hookFailedPrivately(MenuBlur.KEY, "Couldn't clear the blur behind a message's menu", error);
        }
    }

    /**
     * Clears the blur, puts the emoji row back and takes the shade and card out. The chat is still removing the menu
     * when this runs, so the two views only hide here and leave the chat on the next turn of the loop.
     */
    private void undo() {
        up.remove(menu);
        if (raised != null) raised.setTranslationY(0f);
        raised = null;
        for (View view : blurred) MenuBlur.screenEffect.accept(view, 0f);
        blurred.clear();
        View shade = lift, moved = floating;
        lift = null;
        floating = null;
        if (shade == null && moved == null) return;
        if (shade != null) shade.setVisibility(View.GONE);
        if (moved != null) moved.setVisibility(View.GONE);
        chat.post(() -> {
            if (shade != null && shade.getParent() == chat) chat.removeView(shade);
            if (moved != null && moved.getParent() == chat) chat.removeView(moved);
        });
    }

    /**
     * The shade between the blurred chat and the menu, with the pressed message drawn sharp on it where it is, or as far
     * higher as the card under it needed.
     */
    static final class Lift extends View {
        final View message;
        final View bubble;
        final View syncedEmojiRow;
        /** How far above the real message its copy is drawn, in pixels. */
        int rise;
        private final int[] at = new int[2];
        private final int[] bubbleAt = new int[2];
        private final int[] origin = new int[2];
        private final Rect showing = new Rect();
        private final long startedAt = SystemClock.uptimeMillis();

        Lift(Context context, View message, View bubble, View syncedEmojiRow) {
            super(context);
            this.message = message;
            this.bubble = bubble;
            this.syncedEmojiRow = syncedEmojiRow;
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void raise(int by) {
            rise = by;
            invalidate();
        }

        float currentTranslationY() {
            float part = Math.min(1f, Math.max(0f, (SystemClock.uptimeMillis() - startedAt) / (float) FADE_MS));
            float inv = 1f - part;
            float eased = 1f - inv * inv * inv;
            return -rise * eased;
        }

        @Override protected void onDraw(Canvas canvas) {
            float part = Math.min(1f, Math.max(0f, (SystemClock.uptimeMillis() - startedAt) / (float) FADE_MS));
            float inv = 1f - part;
            float eased = 1f - inv * inv * inv;
            canvas.drawColor(Color.argb(Math.round(LIGHT_DIM * 255f * eased), 0, 0, 0));
            if (syncedEmojiRow != null && rise != 0) {
                float targetEmojiY = -rise * eased;
                if (syncedEmojiRow.getTranslationY() != targetEmojiY) {
                    syncedEmojiRow.setTranslationY(targetEmojiY);
                }
            }
            if (message == null || !message.isAttachedToWindow() || message.getVisibility() != View.VISIBLE
                    || message.getWidth() <= 0 || message.getHeight() <= 0) {
                if (part < 1f) postInvalidateOnAnimation();
                return;
            }
            if (!message.getLocalVisibleRect(showing) || showing.isEmpty()) {
                showing.set(0, 0, message.getWidth(), message.getHeight());
            }
            message.getLocationInWindow(at);
            getLocationInWindow(origin);
            float dx = at[0] - origin[0];
            float dy = at[1] - origin[1] - rise * eased;
            float scale = 1f + (HOLD_SCALE - 1f) * eased;
            // Anchor left-aligned (received) messages at x=0 so scaling up expands rightward
            // and keeps the sender's profile picture on the far left fully visible.
            float bubbleCenterX = dx + message.getWidth() * 0.5f;
            if (bubble != null && bubble.isAttachedToWindow()) {
                bubble.getLocationInWindow(bubbleAt);
                bubbleCenterX = (bubbleAt[0] - origin[0]) + bubble.getWidth() * 0.5f;
            }
            float pivotX = bubbleCenterX < getWidth() * 0.5f ? 0f : message.getWidth();
            float pivotY = message.getHeight() * 0.5f;
            int saved = canvas.save();
            canvas.translate(dx, dy);
            canvas.scale(scale, scale, pivotX, pivotY);
            canvas.clipRect(showing);
            // draw() skips the view's own layer, and a Like tints itself with a blend that needs one to stay on the glyph.
            if (message.getLayerType() != View.LAYER_TYPE_NONE) {
                canvas.saveLayer(showing.left, showing.top, showing.right, showing.bottom, null);
            }
            message.draw(canvas);
            canvas.restoreToCount(saved);
            if (part < 1f) postInvalidateOnAnimation();
        }
    }
}
