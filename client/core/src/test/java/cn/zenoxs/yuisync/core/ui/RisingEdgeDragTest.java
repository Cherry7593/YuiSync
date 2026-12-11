package cn.zenoxs.yuisync.core.ui;

import org.junit.jupiter.api.Test;

import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 进度条拖动只认「滑槽内左键上升沿」，残留按键 / 槽外按下 / 丢失松开都不得误触发 seek。 */
class RisingEdgeDragTest {
    private static final Rect TRACK = new Rect(100, 50, 200, 6);

    private static RisingEdgeDrag armedDrag() {
        RisingEdgeDrag d = new RisingEdgeDrag(false);
        d.setTrack(TRACK, true);
        return d;
    }

    @Test
    void pressInsideTrackThenReleaseCommitsFinalFraction() {
        RisingEdgeDrag d = armedDrag();
        assertTrue(d.press(0, 150, 52));
        assertTrue(d.dragging());
        d.move(250);
        assertEquals(0.75, d.display(0.1), 1e-9, "拖动中显示预览位置而不是真实进度");
        OptionalDouble r = d.release(0, 200);
        assertTrue(r.isPresent());
        assertEquals(0.5, r.getAsDouble(), 1e-9);
        assertFalse(d.dragging());
        assertEquals(0.1, d.display(0.1), 1e-9);
    }

    @Test
    void residualButtonHeldWhenScreenOpensIsIgnoredUntilReleased() {
        RisingEdgeDrag d = new RisingEdgeDrag(true);
        d.setTrack(TRACK, true);
        // 切屏前按下的左键在新界面里松开：不得提交。
        assertTrue(d.release(0, 180).isEmpty());
        // 松开后的下一次按下才是有效上升沿。
        assertTrue(d.press(0, 180, 52));
        assertTrue(d.release(0, 180).isPresent());
    }

    @Test
    void residualHeldButtonWithoutReleaseEventNeverStartsDrag() {
        RisingEdgeDrag d = new RisingEdgeDrag(true);
        d.setTrack(TRACK, true);
        // 收到一次按下事件但此前没观察到松开（游戏按键残留 / 重复事件），不是上升沿。
        assertFalse(d.press(0, 180, 52));
        d.poll(true);
        assertFalse(d.dragging());
        d.poll(false);
        assertTrue(d.press(0, 180, 52), "物理松开后上膛");
    }

    @Test
    void pressOutsideTrackThenSlidingInDoesNotDrag() {
        RisingEdgeDrag d = armedDrag();
        assertFalse(d.press(0, 50, 52));
        d.move(150);
        assertFalse(d.dragging());
        assertTrue(d.release(0, 150).isEmpty());
        assertFalse(d.press(0, 150, 80), "滑槽纵向范围之外也不行");
    }

    @Test
    void onlyLeftButtonAndOnlyWhenControllable() {
        RisingEdgeDrag d = armedDrag();
        assertFalse(d.press(1, 150, 52), "右键不拖");
        d.release(1, 150);
        d.setTrack(TRACK, false);
        assertFalse(d.press(0, 150, 52), "无控制权时置灰");
        d.release(0, 150);
        d.setTrack(TRACK, true);
        assertTrue(d.press(0, 150, 52));
        d.setTrack(TRACK, false);
        assertFalse(d.dragging(), "拖动中失去控制权立即取消");
        assertTrue(d.release(0, 150).isEmpty());
    }

    @Test
    void lostReleaseEventCancelsWithoutSeeking() {
        RisingEdgeDrag d = armedDrag();
        assertTrue(d.press(0, 150, 52));
        d.poll(true);
        assertTrue(d.dragging());
        d.poll(false); // 在窗口外松开，没收到事件
        assertFalse(d.dragging());
        assertTrue(d.release(0, 150).isEmpty());
    }

    @Test
    void cancelRequiresFreshReleaseBeforeNextDrag() {
        RisingEdgeDrag d = armedDrag();
        assertTrue(d.press(0, 150, 52));
        d.cancel(); // 失焦 / 关闭界面
        assertFalse(d.dragging());
        assertFalse(d.press(0, 150, 52));
        d.release(0, 150);
        assertTrue(d.press(0, 150, 52));
    }

    @Test
    void fractionClampsToTrackEnds() {
        RisingEdgeDrag d = armedDrag();
        assertTrue(d.press(0, 100, 50));
        d.move(-500);
        assertEquals(0, d.fraction(), 1e-9);
        assertEquals(1.0, d.release(0, 999).getAsDouble(), 1e-9);
    }
}
