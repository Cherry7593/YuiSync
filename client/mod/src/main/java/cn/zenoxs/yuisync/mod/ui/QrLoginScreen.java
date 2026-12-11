package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.netease.NeteaseAccount;
import cn.zenoxs.yuisync.core.netease.QrStatus;
import cn.zenoxs.yuisync.core.ui.Labels;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.NeteaseState;
import cn.zenoxs.yuisync.mod.YuiSyncSession;

/**
 * 网易云扫码登录弹窗：二维码矩阵在后台生成位图、渲染线程上传为纹理，按高对比度黑白方块绘制；每 2 秒轮询状态。
 * 已登录时显示账号并可退出或重新扫码。
 */
public final class QrLoginScreen extends ModalScreen {
    private boolean started;
    private long successAt;

    public QrLoginScreen(YuiSyncSession session, BaseScreen parent) {
        super(session, parent, Messages.Settings.LOGIN_NETEASE);
    }

    @Override
    protected int panelWidth() {
        return 230;
    }

    @Override
    protected int panelHeight() {
        return 236;
    }

    @Override
    protected void buildModal() {
        NeteaseState n = session.ncm();
        n.ensureAccount();
        if (!started && !n.loggedIn()) start();
    }

    private void start() {
        started = true;
        successAt = 0;
        session.ncm().startLogin(false);
    }

    @Override
    protected void update() {
        if (successAt > 0 && System.currentTimeMillis() - successAt > 1200) onClose();
    }

    @Override
    public void onClose() {
        if (session.ncm().qrStatus() != QrStatus.SUCCESS) session.ncm().cancelLogin();
        super.onClose();
    }

    @Override
    protected void drawModal(Gfx g, Rect body, float delta) {
        NeteaseState n = session.ncm();
        int cx = body.x() + body.w() / 2;
        NeteaseAccount acc = n.account();
        if (!started && acc != null) {
            g.textCentered(Messages.NETEASE_LOGGED_IN, cx, body.y() + 20, p.text());
            String who = acc.nickname() + (acc.vip() ? "  " + Labels.VIP : "");
            g.textCentered(g.trim(who, body.w()), cx, body.y() + 34, p.accent());
            int lw = btnW(g, Labels.QR_LOGIN);
            int ow = btnW(g, Messages.Settings.LOGOUT);
            int total = lw + ow + GAP;
            int bx = cx - total / 2;
            button(g, new Rect(bx, body.y() + 58, ow, BTN_H), Messages.Settings.LOGOUT, Btn.DANGER, true,
                    () -> after(n.logout(), v -> {
                        session.toast(Messages.NETEASE_LOGGED_OUT);
                        if (McBridge.currentScreen() == this) onClose();
                    }));
            button(g, new Rect(bx + ow + GAP, body.y() + 58, lw, BTN_H), Labels.QR_LOGIN, Btn.SECONDARY, true, this::start);
            return;
        }

        QrStatus st = n.qrStatus();
        int size = Math.max(60, Math.min(body.w() - 40, body.h() - 46));
        Rect box = new Rect(cx - size / 2, body.y() + 2, size, size);
        g.round(box, 3, 0xFFFFFFFF);
        UiTextures.Tex qr = session.textures().qr();
        if (qr != null && (st == QrStatus.WAITING_SCAN || st == QrStatus.WAITING_CONFIRM)) {
            Rect img = box.inset(3);
            g.image(qr.id(), img.x(), img.y(), img.w(), img.h(), qr.width(), qr.height());
            if (st == QrStatus.WAITING_CONFIRM) g.rect(img, 0xB0FFFFFF);
        } else {
            String mark = st == QrStatus.SUCCESS ? "✔" : "…";
            g.textCentered(mark, cx, box.y() + size / 2 - 4, 0xFF181B20);
        }
        String msg;
        int color = p.textDim();
        boolean retry = false;
        if (st == null) {
            msg = Messages.QR_SCAN;
        } else {
            switch (st) {
                case WAITING_SCAN -> msg = Messages.QR_SCAN;
                case WAITING_CONFIRM -> {
                    msg = Messages.QR_SCANNED;
                    color = p.accent();
                }
                case SUCCESS -> {
                    msg = Messages.NETEASE_LOGGED_IN;
                    color = p.online();
                    if (successAt == 0) successAt = System.currentTimeMillis();
                }
                case EXPIRED -> {
                    msg = Messages.QR_EXPIRED;
                    retry = true;
                }
                default -> {
                    msg = n.qrError() == null ? "网易云登录失败" : n.qrError();
                    color = p.danger();
                    retry = true;
                }
            }
        }
        g.textCentered(g.trim(msg, body.w()), cx, box.bottom() + 8, color);
        if (retry) {
            int w = btnW(g, Labels.QR_LOGIN);
            button(g, new Rect(cx - w / 2, box.bottom() + 22, w, BTN_H), Labels.QR_LOGIN, Btn.PRIMARY, true, this::start);
        }
    }
}
