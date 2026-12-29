package cn.zenoxs.yuisync.mod;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.netease.NeteaseAccount;
import cn.zenoxs.yuisync.core.netease.NeteaseClient;
import cn.zenoxs.yuisync.core.netease.NeteaseMusicSource;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.NeteasePlaylist;
import cn.zenoxs.yuisync.core.netease.NeteaseTrack;
import cn.zenoxs.yuisync.core.netease.PersonalFmController;
import cn.zenoxs.yuisync.core.netease.QrLogin;
import cn.zenoxs.yuisync.core.netease.QrLoginFlow;
import cn.zenoxs.yuisync.core.netease.QrStatus;
import cn.zenoxs.yuisync.core.room.BatchAddResult;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.ui.ArgbImage;
import cn.zenoxs.yuisync.core.ui.Images;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 网易云相关的界面状态：账号、扫码登录、搜索结果、我的歌单。网络请求都在后台线程，结果投递回主线程后再写字段；
 * 界面只在主线程读取。凭据只在 {@link NeteaseClient} 内部，绝不进入本类。
 */
public final class NeteaseState {
    private final YuiSyncSession session;
    private final NeteaseClient client;
    private final NeteaseMusicSource source;
    private final ScheduledExecutorService background;

    // 账号
    private NeteaseAccount account;
    private boolean accountChecked;
    // 扫码登录
    private QrLoginFlow flow;
    private QrStatus qrStatus;
    private String qrError;
    private long qrSeq;
    // 搜索
    private String query = "";
    private List<NeteaseTrack> results = List.of();
    private boolean searching;
    private boolean searched;
    private String searchError;
    private long searchSeq;
    // 歌单
    private List<NeteasePlaylist> playlists;
    private boolean playlistsLoading;
    private NeteasePlaylist openPlaylist;
    private List<NeteaseTrack> playlistTracks;
    private boolean tracksLoading;
    private long openSeq;
    // 私人漫游（状态在控制器内部，线程安全；界面每帧直接读取）
    private final PersonalFmController fm;

    NeteaseState(YuiSyncSession session, NeteaseClient client, NeteaseMusicSource source, ScheduledExecutorService background) {
        this.session = session;
        this.client = client;
        this.source = source;
        this.background = background;
        this.fm = new PersonalFmController(PersonalFmController.of(client), new PersonalFmController.RoomOps() {
            @Override
            public CompletableFuture<BatchAddResult> addTracks(String roomId, List<TrackRef> tracks) {
                return session.client().rooms().refillQueue(tracks, roomId);
            }

            @Override
            public CompletableFuture<Void> skip(String roomId, long expectedStateVersion) {
                return session.client().skip(roomId, expectedStateVersion);
            }
        }, background, session::notice, System::currentTimeMillis);
    }

    // ======================= 账号 =======================

    public NeteaseAccount account() {
        return account;
    }

    public boolean loggedIn() {
        return account != null;
    }

    /** 首次读取时后台校验登录态。 */
    public void ensureAccount() {
        if (accountChecked) return;
        accountChecked = true;
        refreshAccount();
    }

    public void refreshAccount() {
        session.async(() -> client.account().orElse(null)).whenComplete((a, e) -> McBridge.onMain(() -> {
            if (e == null) account = a;
        }));
    }

    // ======================= 扫码登录 =======================

    public QrStatus qrStatus() {
        return qrStatus;
    }

    public String qrError() {
        return qrError;
    }

    /**
     * 获取二维码并开始轮询。二维码位图在后台线程生成，回到主线程后上传为纹理。
     *
     * @param chat 指令入口：同时把二维码画到聊天栏
     */
    public void startLogin(boolean chat) {
        cancelLogin();
        long seq = ++qrSeq;
        qrStatus = null;
        qrError = null;
        session.textures().clearQr();
        QrLoginFlow f = new QrLoginFlow(client, background, 2000, (status, qr, acc, error) -> {
            ArgbImage img = status == QrStatus.WAITING_SCAN && qr != null ? Images.qr(qr.matrix(), 2, 4) : null;
            McBridge.onMain(() -> {
                if (seq != qrSeq) return;
                onQrStatus(status, qr, acc, error, img, chat);
            });
        });
        flow = f;
        f.start().exceptionally(e -> {
            McBridge.onMain(() -> {
                if (seq != qrSeq) return;
                qrStatus = QrStatus.FAILED;
                qrError = "获取二维码失败：" + SyncException.describe(e);
                if (chat) McBridge.chatError(qrError);
            });
            return null;
        });
    }

    private void onQrStatus(QrStatus status, QrLogin qr, NeteaseAccount acc, String error, ArgbImage img, boolean chat) {
        qrStatus = status;
        switch (status) {
            case WAITING_SCAN -> {
                if (img != null) session.textures().setQr(img);
                if (chat) {
                    McBridge.chatQr(qr.matrix());
                    McBridge.chat(Messages.QR_SCAN);
                }
            }
            case WAITING_CONFIRM -> {
                if (chat) McBridge.chat(Messages.QR_SCANNED);
            }
            case SUCCESS -> {
                session.notice(Messages.NETEASE_LOGGED_IN);
                account = acc;
                accountChecked = true;
                if (acc == null) refreshAccount();
                playlists = null;
                openPlaylist = null;
                playlistTracks = null;
                source.invalidate();
                session.client().rooms().retryCurrentTrack();
                session.textures().clearQr();
            }
            case EXPIRED -> {
                if (chat) McBridge.chat(Messages.QR_EXPIRED);
                session.textures().clearQr();
            }
            case FAILED -> {
                qrError = "网易云登录失败：" + (error == null ? "请稍后再试" : error);
                if (chat) McBridge.chatError(qrError);
                session.textures().clearQr();
            }
        }
    }

    /** 关闭扫码弹窗 / 重新获取时取消旧轮询。 */
    public void cancelLogin() {
        QrLoginFlow f = flow;
        flow = null;
        qrSeq++;
        if (f != null) f.cancel();
        session.textures().clearQr();
    }

    public CompletableFuture<Void> logout() {
        cancelLogin();
        return session.async(() -> {
            client.logout();
            source.invalidate();
            return (Void) null;
        }).whenComplete((v, e) -> McBridge.onMain(() -> {
            if (e == null) {
                account = null;
                playlists = null;
                openPlaylist = null;
                playlistTracks = null;
            }
        }));
    }

    // ======================= 搜索 =======================

    public String query() {
        return query;
    }

    public List<NeteaseTrack> results() {
        return results;
    }

    public boolean searching() {
        return searching;
    }

    public boolean searched() {
        return searched;
    }

    /** 最近一次搜索失败的原因（成功为 null）。 */
    public String searchError() {
        return searchError;
    }

    public void search(String q) {
        String kw = q == null ? "" : q.trim();
        if (kw.isEmpty()) return;
        query = kw;
        searching = true;
        long seq = ++searchSeq;
        session.async(() -> client.search(kw, 30, 0)).whenComplete((list, e) -> McBridge.onMain(() -> {
            if (seq != searchSeq) return;
            searching = false;
            searched = true;
            if (e != null) {
                results = List.of();
                searchError = SyncException.describe(e);
            } else {
                results = list;
                searchError = null;
            }
        }));
    }

    /** 本机已确认这首歌暂时不可播（只读内存，不请求网络）。 */
    public boolean knownUnavailable(long id) {
        return source.knownUnavailable(id);
    }

    // ======================= 我的歌单 =======================

    public List<NeteasePlaylist> playlists() {
        return playlists;
    }

    public boolean playlistsLoading() {
        return playlistsLoading;
    }

    public NeteasePlaylist openPlaylist() {
        return openPlaylist;
    }

    public List<NeteaseTrack> playlistTracks() {
        return playlistTracks;
    }

    public boolean tracksLoading() {
        return tracksLoading;
    }

    public void ensurePlaylists() {
        if (playlists != null || playlistsLoading || !loggedIn()) return;
        playlistsLoading = true;
        session.async(() -> client.userPlaylists(50, 0)).whenComplete((list, e) -> McBridge.onMain(() -> {
            playlistsLoading = false;
            if (e != null) {
                playlists = List.of();
                session.toastError(e);
            } else {
                playlists = list;
            }
        }));
    }

    public void open(NeteasePlaylist p) {
        long seq = ++openSeq;
        openPlaylist = p;
        playlistTracks = null;
        tracksLoading = false;
        if (p == null) return;
        tracksLoading = true;
        session.async(() -> client.playlistTracks(p.id())).whenComplete((list, e) -> McBridge.onMain(() -> {
            if (seq != openSeq) return;
            tracksLoading = false;
            if (e != null) {
                playlistTracks = List.of();
                session.toastError(e);
            } else {
                playlistTracks = list;
            }
        }));
    }

    /** 通过歌单链接 / ID 打开任意公开歌单（未登录也可）。 */
    public void openPlaylistById(long id) {
        long seq = ++openSeq;
        openPlaylist = new NeteasePlaylist(id, "歌单 " + id, 0, null, null, false);
        playlistTracks = null;
        tracksLoading = true;
        session.async(() -> client.playlistDetail(id)).whenComplete((d, e) -> McBridge.onMain(() -> {
            if (seq != openSeq) return;
            tracksLoading = false;
            if (e != null) {
                playlistTracks = List.of();
                session.toast(Messages.PLAYLIST_LOAD_FAILED);
                return;
            }
            openPlaylist = d.info();
            playlistTracks = d.tracks();
            if (d.tracks().isEmpty()) session.toast(Messages.PLAYLIST_EMPTY);
        }));
    }

    // ======================= 私人漫游 =======================

    public PersonalFmController fm() {
        return fm;
    }

    /** 在当前房间开启私人漫游（官方频道有每人待播上限与电台兜底，不允许漫游自动续歌）。 */
    public boolean fmStart() {
        RoomSnapshot snap = session.client().rooms().snapshot();
        return fm.start(snap, session.client().selfUuid());
    }

    public void fmStop() {
        fm.stop();
    }

    /** 「换一批」：刷新推荐候选。 */
    public CompletableFuture<List<NeteaseTrack>> fmRefresh() {
        return fm.refreshCandidates();
    }

    /**
     * 「不喜欢」：切到下一首并上报；当前没有网易云歌曲返回 false。
     *
     * @param shown 玩家点击时界面显示的那份快照（核对房间与时间轴版本，已切歌则静默放弃）
     */
    public boolean fmTrash(RoomSnapshot shown) {
        return fm.trashCurrent(shown);
    }
}
