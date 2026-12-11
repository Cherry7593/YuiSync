package cn.zenoxs.yuisync.core.audio;

import org.junit.jupiter.api.Test;

import static cn.zenoxs.yuisync.core.audio.DriftController.Action.HARD_RESYNC;
import static cn.zenoxs.yuisync.core.audio.DriftController.Action.NONE;
import static cn.zenoxs.yuisync.core.audio.DriftController.Action.SOFT_RESYNC;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DriftControllerTest {

    @Test
    void smallDriftIsIgnored() {
        DriftController d = new DriftController();
        for (int i = 0; i < 10; i++) {
            assertEquals(NONE, d.evaluate(10_000, 10_000 - 79.9).action());
            assertEquals(NONE, d.evaluate(10_000, 10_000 + 60).action());
        }
        assertEquals(0, d.streak());
    }

    @Test
    void mediumDriftNeedsTwoConsecutiveSameDirection() {
        DriftController d = new DriftController();
        DriftController.Decision first = d.evaluate(10_000, 9_850);
        assertEquals(NONE, first.action());
        assertEquals(150, first.deltaMs(), 1e-9);
        DriftController.Decision second = d.evaluate(13_000, 12_860);
        assertEquals(SOFT_RESYNC, second.action());
        assertEquals(140, second.deltaMs(), 1e-9);
        // 触发一次后重新计数（防抖：不会连续每次都重定位）。
        assertEquals(NONE, d.evaluate(16_000, 15_860).action());
        assertEquals(SOFT_RESYNC, d.evaluate(19_000, 18_860).action());
    }

    @Test
    void alternatingDirectionNeverTriggersSoftResync() {
        DriftController d = new DriftController();
        for (int i = 0; i < 20; i++) {
            double sign = i % 2 == 0 ? 1 : -1;
            assertEquals(NONE, d.evaluate(10_000, 10_000 - sign * 200).action(), "第 " + i + " 次");
        }
    }

    @Test
    void streakResetsWhenBackInsideTolerance() {
        DriftController d = new DriftController();
        assertEquals(NONE, d.evaluate(0, -100).action());
        assertEquals(NONE, d.evaluate(0, -10).action());
        assertEquals(NONE, d.evaluate(0, -100).action());
        assertEquals(SOFT_RESYNC, d.evaluate(0, -100).action());
    }

    @Test
    void largeDriftAlignsImmediately() {
        DriftController d = new DriftController();
        DriftController.Decision behind = d.evaluate(10_000, 9_600);
        assertEquals(HARD_RESYNC, behind.action());
        assertEquals(400, behind.deltaMs(), 1e-9);
        DriftController.Decision ahead = d.evaluate(10_000, 12_000);
        assertEquals(HARD_RESYNC, ahead.action());
        assertEquals(-2000, ahead.deltaMs(), 1e-9);
    }

    @Test
    void boundariesFollowProtocol() {
        DriftController d = new DriftController();
        assertEquals(NONE, d.evaluate(1000, 920).action());        // 80ms：进入防抖区，首次不动作
        assertEquals(SOFT_RESYNC, d.evaluate(1000, 650).action()); // 350ms：仍属防抖区，第二次同向
        assertEquals(HARD_RESYNC, d.evaluate(1000, 649).action()); // 351ms：立即对齐
    }

    @Test
    void hardResyncClearsPendingStreak() {
        DriftController d = new DriftController();
        assertEquals(NONE, d.evaluate(0, -150).action());
        assertEquals(HARD_RESYNC, d.evaluate(0, -1000).action());
        assertEquals(NONE, d.evaluate(0, -150).action());
    }
}
