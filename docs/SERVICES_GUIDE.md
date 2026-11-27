# Giải thích Chi tiết Từng Hàm trong Các Service — BitTorrent-Lite

Tài liệu này giải thích từng phương thức (method) trong toàn bộ các lớp `service` (và các thành phần cốt lõi liên kết trực tiếp với service) của dự án, giúp bạn nắm rõ luồng chạy từ đầu đến cuối để dễ dàng bảo trì và vấn đáp đồ án.

---

## Tổng quan Luồng Hoạt động của Hệ thống

```mermaid
flowchart LR
  UI[React Dashboard] -->|REST / WebSocket| NC[NodeController]
  NC --> NS[NodeService]
  NS --> NDS[NodeDashboardService]
  NS --> PR[PeerRuntime]
  NDS --> PR
  PR --> PDM[ParallelDownloadManager]
  PR --> TFT[TitForTatManager]
  PDM -->|HTTP: register/heartbeat/swarm| TC[TrackerController]
  TC --> TS[TrackerService]
  PDM -->|TCP: Fetch chunks song song| PTS[PeerTcpServer / Worker]
  PTS --> TFT
  PTS --> CS[ChunkStore]
  PDM --> CS
```

---

## 1. Module `tracker-server` (Student 1 — Central Tracker & Directory Server)

### `TrackerService`
File: [`tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/service/TrackerService.java`](../tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/service/TrackerService.java)

Quản lý danh mục file `.torrent` và danh sách các peer đang hoạt động trong bộ nhớ RAM bằng hai bảng băm đồng thời (`ConcurrentHashMap`):
- `torrents`: Lưu `fileId -> TorrentMetadata`.
- `swarms`: Lưu `fileId -> (peerId -> PeerNodeInfo)`.

| Phương thức | Vai trò & Cách hoạt động chi tiết |
| :--- | :--- |
| `TrackerService(Clock clock, long ttlSeconds)` | **Hàm khởi tạo**: Nhận `Clock` (để đo thời gian thực hoặc clock giả lập khi test) và `ttlSeconds` (mặc định `20` giây — thời gian sống tối đa của một peer nếu không gửi heartbeat). |
| `validateEndpoint(String peerId, String address, int port)` | **Kiểm tra hợp lệ địa chỉ Peer**: Đảm bảo `peerId` chỉ chứa ký tự an toàn `[a-zA-Z0-9_-]`, `ipAddress` hợp lệ và `tcpPort` nằm trong khoảng `1..65535`. Ném `IllegalArgumentException` nếu sai. |
| `register(TorrentMetadata metadata, String peerId, String username, String ipAddress, int tcpPort)` | **Đăng ký file `.torrent` mới**: Kiểm tra tính hợp lệ của endpoint và metadata. Nếu `fileId` đã tồn tại nhưng nội dung `chunkHashes` khác nhau thì ném lỗi `409 CONFLICT`. Sau đó lưu metadata vào `torrents`, tự động tạo tập toàn bộ chunk `0..totalChunks-1` và gọi `heartbeat(..., "started")` để đánh dấu peer này là Seeder ban đầu. |
| `list()` | **Lấy danh sách tất cả file trong hệ thống**: Trả về danh sách `TorrentMetadata` đã được sắp xếp theo tên file (`fileName`) rồi đến `fileId`. |
| `get(String fileId)` | **Lấy metadata của 1 file**: Tra cứu trong `torrents`. Nếu không thấy thì ném `AppException(TORRENT_NOT_FOUND)` (HTTP 404). |
| `heartbeat(HeartbeatRequest r)` | **Xử lý Soft-State Heartbeat định kỳ**: Kiểm tra `fileId` tồn tại, các chỉ số trong `availableChunks` phải nằm trong `0..totalChunks-1`, và kiểm tra sự kiện vòng đời (`started`, `completed`, `stopped`). Nếu event là `"stopped"` thì xóa peer khỏi `swarms`. Ngược lại, cập nhật lại `PeerNodeInfo` kèm thời gian `lastHeartbeat = clock.instant()` và danh sách chunk mới nhất. |
| `swarm(String fileId)` | **Trả về danh sách Active Peers của 1 file**: Kiểm tra file tồn tại, lấy tất cả peer trong `swarms.get(fileId)`, lọc chỉ giữ những peer còn sống (`isAlive(peer)`), và sắp xếp theo `peerId`. |
| `availability(String fileId)` | **Tính độ sẵn có (số lượng nguồn) cho từng chunk**: Duyệt qua toàn bộ active peers trả về từ `swarm(fileId)` và đếm xem mỗi `chunkIndex` đang có bao nhiêu peer sở hữu. Trả về đối tượng `SwarmAvailability` gồm mảng số đếm `availability[]` và danh sách các chunk có 0 nguồn (`unavailableChunks`). |
| `scheduledPrune()` | **Tác vụ nền `@Scheduled` (mỗi 5 giây)**: Tự động gọi `pruneDeadPeers()` định kỳ để dọn dẹp các peer đã chết khỏi bộ nhớ RAM. |
| `pruneDeadPeers()` | **Xóa Dead Peers**: Duyệt toàn bộ `swarms`, kiểm tra từng peer bằng `isAlive()`. Nếu peer quá hạn TTL (`> 20s` không gửi heartbeat), xóa nguyên tử khỏi `ConcurrentHashMap` bằng `swarm.remove(key, current)` để tránh xóa nhầm peer vừa kịp gửi heartbeat lại. Trả về tổng số peer đã bị xóa. |
| `isAlive(PeerNodeInfo peer)` | **Kiểm tra peer còn sống hay không**: So sánh khoảng thời gian từ `peer.lastHeartbeat()` đến `clock.instant()`. Nếu vượt quá `peerTtl` (20 giây) thì trả về `false`. |

---

## 2. Module `peer-node` (Student 2 — Seeder/Uploader Policy)

### `TitForTatManager`
File: [`peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/TitForTatManager.java`](../peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/TitForTatManager.java)

Triển khai thuật toán **"Tit-for-Tat"** (Chapter 2, Fig. 2-14): Ưu tiên upload cho những peer đã upload nhiều dữ liệu nhất cho mình trong 10 giây gần nhất, và dành 1 suất ngẫu nhiên (*Optimistic Unchoke*) để khám phá peer mới.

| Phương thức | Vai trò & Cách hoạt động chi tiết |
| :--- | :--- |
| `TitForTatManager(Clock clock, RandomGenerator random)` | **Hàm khởi tạo**: Nhận `Clock` để tính cửa sổ trượt 10 giây và chu kỳ xoay vòng 30 giây, cùng `RandomGenerator` để chọn ngẫu nhiên peer optimistic. |
| `registerPeer(String peerId)` | **Đăng ký peer mới**: Khởi tạo hàng đợi `ArrayDeque<Sample>` cho `peerId` nếu chưa có trong bản đồ `contributions`. |
| `recordContribution(String peerId, long bytes)` | **Ghi nhận đóng góp thật (khi mình tải được chunk từ peer đó)**: Cộng dồn `bytes` vào `receivedTotals` và gọi `credit()` để thêm mẫu `(thời gian, số byte)` vào cửa sổ trượt 10 giây. |
| `recordReportedContribution(String peerId, long cumulativeBytes)` | **Ghi nhận số byte do peer đối phương báo cáo trong gói tin TCP**: Sử dụng giá trị tích lũy (`Math.max(previous, cumulativeBytes)`) để tránh việc gói tin lặp lại làm cộng trùng điểm đóng góp. Chỉ tính phần chênh lệch tăng thêm. |
| `credit(String peerId, long bytes)` | **Hàm nội bộ thêm mẫu đóng góp**: Nếu `bytes > 0`, thêm một `Sample(clock.instant(), bytes)` vào cuối hàng đợi `contributions` của peer. |
| `contribution(String peerId)` | **Tính tổng byte đóng góp trong 10 giây gần nhất**: Loại bỏ các mẫu cũ hơn `now - 10s` ở đầu hàng đợi `Deque`, sau đó cộng tổng số byte của các mẫu còn lại. |
| `recalculate()` | **Tính toán lại danh sách Unchoke (chạy mỗi 10 giây)**: Tính điểm `contribution()` cho tất cả peer, sắp xếp giảm dần theo tốc độ đóng góp và chọn **Top-4 peer** vào tập `unchoked`. Nếu chưa có `optimistic` peer, hoặc peer đó đã lọt vào top-4, hoặc đã qua **30 giây** kể từ lần đổi gần nhất (`lastRotation`), hệ thống chọn ngẫu nhiên 1 peer ngoài top-4 làm `optimistic` mới. |
| `unchokedPeers()` / `optimisticPeer()` | **Lấy trạng thái chính sách hiện tại**: Trả về tập Top-4 peer đang được unchoke và peer đang được optimistic unchoke (dùng để hiển thị lên bảng Active Peers trên Dashboard). |
| `mayUpload(String peerId, boolean completeSeeder)` | **Quyết định có cho phép upload chunk hay Choke**: Trả về `true` nếu node hiện tại đã là Seeder hoàn chỉnh (`completeSeeder == true`), hoặc `peerId` nằm trong Top-4 `unchoked`, hoặc `peerId` là `optimistic` peer. Ngược lại trả về `false` (server sẽ gửi mã `CHOKED`). |
| `recordUpload(String peerId, long bytes)` / `uploadedTo(String peerId)` | **Theo dõi lượng dữ liệu đã upload**: Dùng `AtomicLong` đếm tổng số byte mình đã gửi thành công cho từng peer để báo lại trong gói `ChunkRequest`. |

*(Ghi chú: `PeerTcpServer` và `PeerConnectionWorker` thuộc tầng `network` của Student 2 sẽ gọi `policy.registerPeer()`, `policy.mayUpload()`, `policy.recordUpload()` cho từng kết nối TCP).*

---

## 3. Module `peer-node` (Student 3 — Leecher/Downloader & Orchestration)

### `ParallelDownloadManager`
File: [`peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/ParallelDownloadManager.java`](../peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/ParallelDownloadManager.java)

Lõi tải file song song đa luồng của Leecher: hỏi danh sách active peers từ Tracker, chia tải xoay vòng qua nhiều peer khác nhau, kiểm tra mã băm SHA-256, ghi trực tiếp vào vị trí offset của file và tự động failover khi peer lỗi.

#### Các phương thức lớp ngoài (`ParallelDownloadManager`)
| Phương thức | Vai trò & Cách hoạt động chi tiết |
| :--- | :--- |
| `ParallelDownloadManager(...)` / `withFileEvents(...)` | **Hàm khởi tạo & Factory**: Nhận danh tính node (`PeerIdentity`), kho lưu đĩa (`ChunkStore`), cổng gọi Tracker (`TrackerGateway`), chính sách `TitForTatManager`, cấu hình timeout (`DownloadSettings`), và callback `events` để đẩy sự kiện tiến độ chunk lên WebSocket/Console. |
| `identity(PeerIdentity identity)` | **Cập nhật danh tính node**: Cho phép đổi `PeerIdentity` khi không có tiến trình download nào đang chạy. |
| `states()` | **Lấy trạng thái tất cả các chunk**: Trả về snapshot bất biến danh sách `ChunkDownloadState` của phiên đang tải (hoặc phiên tải gần nhất). |
| `download(String fileId)` / `download(String fileId, BooleanSupplier cancellation)` | **Điều phối phiên tải file**:<br>1. Khóa vòng đời đảm bảo mỗi thời điểm chỉ chạy 1 phiên tải.<br>2. Gọi `tracker.metadata(fileId)` và chuẩn bị file đích trên đĩa qua `store.prepare(metadata)`.<br>3. Gửi heartbeat đăng ký tham gia swarm, gọi `session.refresh()` lấy danh sách peer và `session.initialize()` xếp hàng đợi các chunk còn thiếu.<br>4. Khởi chạy **5 worker threads song song** qua `ExecutorCompletionService`.<br>5. Vòng lặp chính theo dõi cho đến khi `completed == totalChunks`, định kỳ 5 giây gọi `session.refresh()` để cập nhật peer mới tham gia.<br>6. Trong khối `finally`, đóng mọi socket đang mở và chờ worker dừng hẳn. |
| `advertise(ChunkStore.StoredFile file)` | **Gửi Heartbeat quảng bá các chunk đang giữ**: Tuần tự hóa dưới `heartbeatLock` để tránh gói heartbeat cũ ghi đè bitfield mới. Tự động gửi event `"completed"` một lần duy nhất khi đủ 100% chunk. Nếu Tracker trả về lỗi `404` (ví dụ Tracker vừa restart mất RAM), tự động gọi `tracker.register()` rồi gửi lại heartbeat. |
| `cancel()` | **Hủy phiên tải hiện tại**: Đánh dấu cờ hủy và gọi `current.stop()` để đóng lập tức các socket đang chạy. |
| `awaitIdle(Duration timeout)` | **Chờ trình tải rảnh**: Đợi cho đến khi toàn bộ worker của phiên tải kết thúc hoàn toàn. |
| `close()` | **Đóng tài nguyên khi tắt ứng dụng**: Hủy phiên tải đang chạy, chờ worker dừng, rồi gửi heartbeat sự kiện `"stopped"` cho tất cả các file đang chia sẻ để báo Tracker xóa mình khỏi swarm. |

#### Các phương thức lớp trong (`ParallelDownloadManager.Session`)
| Phương thức | Vai trò & Cách hoạt động chi tiết |
| :--- | :--- |
| `Session(StoredFile file, BooleanSupplier cancellation)` | **Khởi tạo phiên tải**: Tạo danh sách trạng thái ban đầu (`PENDING`) cho toàn bộ `0..totalChunks-1`. |
| `snapshot()` | **Chụp ảnh trạng thái**: Trả về bản sao bất biến (`List.copyOf(chunks)`) an toàn cho đa luồng. |
| `initialize()` | **Khởi tạo hàng đợi tải (Rarest-First)**: Chunk nào đã có sẵn trên đĩa thì đánh dấu `COMPLETED` ngay. Các chunk còn thiếu được sắp xếp tăng dần theo **số lượng peer sở hữu** (chunk hiếm nhất đứng đầu hàng đợi `queue`). |
| `refresh()` | **Làm mới danh sách Swarm**: Gọi `tracker.swarm(fileId)` để lấy danh sách các peer đang hoạt động mới nhất và lưu vào biến `volatile swarm`. |
| `checkActive()` | **Kiểm tra điều kiện dừng**: Ném `InterruptedIOException` nếu bị cancel/interrupt, hoặc `SocketTimeoutException` nếu quá hạn `deadline`. |
| `choose(int index)` | **Chọn Peer tối ưu & Phân tải đa nguồn (Multi-Peer Round-Robin)**: Lọc các peer khác chính mình, có sở hữu chunk `index`, và không đang bị phạt `cooldown`. Sắp xếp ưu tiên:<br>1. `loads` nhỏ nhất (ít kết nối đang mở nhất).<br>2. `assignedCounts` nhỏ nhất (đã được giao ít chunk nhất $\rightarrow$ ép chia tải xoay vòng đều giữa tất cả các peer).<br>3. `peerId`. |
| `work()` | **Vòng lặp của mỗi Download Worker (5 luồng chạy song song)**:<br>1. Lấy 1 `chunkIndex` ở đầu `queue`.<br>2. Gọi `choose(index)` chọn 1 peer. Nếu chưa có peer rảnh thì đẩy lại cuối queue và nghỉ 50ms.<br>3. Chuyển trạng thái sang `DOWNLOADING`, gọi `fetch(index, peer)` tải mảng byte qua TCP.<br>4. Chuyển sang `VERIFYING`, tính `Hashing.sha256(data)` so với `expectedHash`.<br>5. **Failover**: Nếu mất kết nối, timeout, bị `CHOKED`, hoặc sai hash SHA-256 $\rightarrow$ đưa peer đó vào `cooldown` 15 giây, cập nhật trạng thái `FAILED_RETRYING` (ghi vào `failoverHistory`), và đẩy `index` trở lại **đầu queue** để worker khác lập tức tải lại từ peer khác.<br>6. Nếu đúng hash: gọi `file.writeVerified(index, data)` ghi đúng offset lên đĩa, cộng điểm đóng góp `policy.recordContribution()`, cập nhật `COMPLETED`, gọi `advertise()` báo Tracker mình đã có thêm chunk này, và tăng biến `completed`. |
| `fetch(int index, PeerNodeInfo peer)` | **Tải 1 chunk qua TCP Socket**: Mở socket tới `peer.ipAddress():peer.tcpPort()`, gửi khung `Handshake` và `ChunkRequest` (kèm số byte đã upload cho peer đó), đọc `WireCodec.Response`. Nếu status khác `OK_DATA` hoặc sai `chunkIndex`/độ dài thì ném `IOException`. |
| `update(...)` | **Cập nhật trạng thái chunk & Phát sự kiện**: Tạo bản ghi `ChunkDownloadState` mới (cộng dồn `attemptCount` và `failoverHistory`) rồi gọi callback `events.accept()` để cập nhật real-time lên UI. |
| `stop()` | **Dừng khẩn cấp phiên tải**: Đặt cờ `stopped = true`, đóng toàn bộ socket trong tập `sockets` để giải phóng các luồng đang chờ đọc mạng, và tắt `workers` pool. |

---

### `PeerRuntime`
File: [`peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/PeerRuntime.java`](../peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/PeerRuntime.java)

Quản lý vòng đời (lifecycle) của một Peer Node khi khởi động, chạy các tác vụ định kỳ (`@Scheduled`) và cầu nối giữa `ChunkStore`, `HttpTrackerClient`, `ParallelDownloadManager` và `TitForTatManager`.

| Phương thức | Vai trò & Cách hoạt động chi tiết |
| :--- | :--- |
| `run(ApplicationArguments arguments)` | **Chạy tự động ngay khi Spring Boot khởi động**:<br>1. Quét toàn bộ các file đã lưu trước đó trong `ChunkStore` (`peer-storage/<peerId>`), nạp trạng thái `SEEDING` vào `NodeEventHub` và tự động đăng ký lại với Tracker để không bị mất danh mục file sau khi restart.<br>2. Nếu người dùng truyền tham số `--peer.seed-file=...`, tự động gọi `publish()`.<br>3. Nếu truyền `--peer.download-file-id=...`, tự động gọi `download()`. |
| `publish(Path source)` | **Chia sẻ (Publish) một file mới lên mạng**: Cắt file và tạo `.torrent` metadata bằng `store.stageSeed()`, đăng ký lên Tracker (`tracker.register()`). Nếu đăng ký thất bại thì xóa bản tạm bằng `store.discardUnpublished()`. Nếu thành công thì đánh dấu `file.announce()`, gửi heartbeat quảng bá và phát sự kiện `SEEDING` lên UI. |
| `stopSeeding(String fileId)` | **Mức 1 — Ngừng chia sẻ 1 file (`Stop seeding`)**: Gọi `file.stopSharing()` (đặt `shareable = false` và xóa marker `published` để từ chối mọi yêu cầu tải chunk qua TCP), đồng thời gửi heartbeat `event = "stopped"` lên Tracker để rời Swarm ngay lập tức. File gốc và bitfield vẫn còn nguyên trên đĩa của Peer đó. |
| `resumeSeeding(String fileId)` | **Bật chia sẻ lại (`Resume seeding`)**: Gọi `file.announce()` và gửi lại danh sách chunk đang có lên Tracker để tham gia lại Swarm mà không cần tải lại file. |
| `deleteLocalFile(String fileId)` | **Mức 3 — Xóa dữ liệu cục bộ của riêng 1 file (`Delete local`)**: Gửi heartbeat `event = "stopped"` cho `fileId`, gọi `store.evict(fileId)` để đóng file và xóa `content.bin`, `bitfield.bin`, `metadata.torrent.json` của **chỉ riêng file đó** trên đĩa Peer (các file khác giữ nguyên), sau đó gọi `events.remove(fileId)` đưa file trên UI về lại *Ready to download*. |
| `download(String fileId)` / `download(String fileId, BooleanSupplier cancellation)` | **Kích hoạt tải file**: Nếu gọi từ CLI startup (chưa có view trên `NodeEventHub`), tự động tạo view và cập nhật trạng thái `DOWNLOADING` $\rightarrow$ `COMPLETED` / `FAILED` / `CANCELLED`. Ủy quyền công việc tải thực tế cho `downloader.download()`. |
| `identity()` / `authenticated()` | **Trả về thông tin định danh node**: Trả về `PeerIdentity` (peerId, username, IP, TCP port) và luôn trả `true` (đã bỏ bước đăng nhập). |
| `heartbeat()` | **Tác vụ nền `@Scheduled` (mỗi 5 giây)**: Nếu node chưa chia sẻ file nào thì gọi `tracker.list()` để kiểm tra kết nối Tracker; nếu đang giữ file thì gọi `downloader.advertise(file)` cho từng file. Ghi log trạng thái `HEARTBEAT` lên Console của Dashboard. |
| `updateChoking()` | **Tác vụ nền `@Scheduled` (mỗi 10 giây)**: Gọi `policy.recalculate()` để cập nhật danh sách Top-4 unchoked peers và optimistic peer theo thuật toán Tit-for-Tat, sau đó phát sự kiện `POLICY` lên Console. |

---

### `NodeDashboardService`
File: [`peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/NodeDashboardService.java`](../peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/NodeDashboardService.java)

Quản lý việc chạy tác vụ tải file **bất đồng bộ (asynchronous)** khi người dùng bấm nút **Download file** hoặc **Re-download from swarm** trên giao diện Web (tránh làm treo HTTP request).

| Phương thức | Vai trò & Cách hoạt động chi tiết |
| :--- | :--- |
| `start(String fileId)` | **Bắt đầu 1 job tải bất đồng bộ**:<br>1. Kiểm tra nếu đang có job chạy thì báo lỗi `409 DOWNLOAD_CONFLICT`.<br>2. Lấy metadata từ Tracker. Nếu file này đã từng tải xong 100% trên đĩa cục bộ (`existing.complete()`), gọi `store.evict(fileId)` để xóa bản cache cũ nhằm thực hiện tải mới hoàn toàn từ mạng.<br>3. Khởi tạo trạng thái `QUEUED` trên `NodeEventHub` và đưa tác vụ vào `SingleThreadExecutor` để chạy ngầm `runtime.download()`, tự động chuyển trạng thái `DOWNLOADING` $\rightarrow$ `COMPLETED` / `CANCELLED` / `FAILED`. |
| `cancel(String fileId)` | **Hủy job đang chạy**: Kiểm tra đúng `fileId` đang chạy, đặt cờ `cancelled = true` và gọi `downloader.cancel()`. |
| `active()` | **Kiểm tra có đang tải hay không**: Trả về `true` nếu `job != null`. |
| `close()` | **Dọn dẹp khi tắt node**: Hủy job đang chạy và tắt `executor` an toàn (chờ tối đa 15 giây). |

---

### `NodeService`
File: [`peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/NodeService.java`](../peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/NodeService.java)

Tầng dịch vụ trung gian phục vụ trực tiếp cho [`NodeController`](../peer-node/src/main/java/vn/nhom11/bittorrent/peer/controller/NodeController.java) (REST API của React Dashboard).

| Phương thức | Vai trò & Cách hoạt động chi tiết |
| :--- | :--- |
| `status(int webPort)` | **Lấy trạng thái tổng quan của Node**: Gom thông tin `peerId`, `username`, `tcpPort`, `webPort`, `trackerUrl`, và trạng thái kết nối heartbeat (`tracker.health()`) vào DTO `NodeInfo`. |
| `snapshot(int webPort)` | **Lấy toàn bộ trạng thái đồng bộ cho UI**: Lấy danh sách file mới nhất từ Tracker (nếu Tracker tạm mất kết nối thì dùng `cachedList()`), sau đó gọi `events.snapshot()` để trả về `{sequence, node, torrents, downloads, events}` cho React đồng bộ trạng thái một lần duy nhất. |
| `torrents()` | **Lấy danh mục file từ Tracker**: Chuyển tiếp lời gọi `tracker.list()`. |
| `availability(String fileId)` | **Lấy độ sẵn có từng chunk từ Tracker**: Chuyển tiếp lời gọi `tracker.availability(fileId)` để hiển thị số nguồn trên tab **Availability**. |
| `swarm(String fileId)` | **Lấy danh sách Active Peers kèm trạng thái Tit-for-Tat**: Gọi `tracker.swarm(fileId)`, với mỗi peer sẽ gắn thêm nhãn `titForTatStatus` (`"UNCHOKED"`, `"OPTIMISTIC"`, hoặc `"CHOKED"`) dựa vào `TitForTatManager` và trạng thái seeder cục bộ. |
| `publish(String name, InputStream content)` | **Nhận file upload từ trình duyệt và Publish**: Chuẩn hóa/kiểm tra tên file an toàn qua `SafeFileNames.forPublish()` (chống Path Traversal), ghi ra thư mục tạm, gọi `runtime.publish(source)` để cắt chunk và đăng ký lên Tracker, rồi xóa file tạm trong `finally`. |
| `download(String fileId)` | **Bắt đầu tải file**: Ủy quyền sang `downloads.start(fileId)`. |
| `cancel(String fileId)` | **Hủy tải file**: Ủy quyền sang `downloads.cancel(fileId)`. |
| `stopSeeding(String fileId)` / `resumeSeeding(String fileId)` | **Mức 1 — Ngừng hoặc bật lại chia sẻ cho 1 file**: Kiểm tra file không đang tải dở rồi ủy quyền cho `runtime.stopSeeding(fileId)` / `runtime.resumeSeeding(fileId)`. |
| `deleteLocalFile(String fileId)` | **Mức 3 — Xóa dữ liệu cục bộ của 1 file**: Tự động hủy phiên tải của file đó nếu đang chạy (`downloads.cancelAndAwait(fileId)`), sau đó gọi `runtime.deleteLocalFile(fileId)` giải phóng dung lượng đĩa cho riêng file đó. |
| `file(String fileId)` | **Xuất file hoàn chỉnh cho nút "Save file"**: Kiểm tra file có tồn tại trong `ChunkStore` và đã đủ 100% chunk (`complete()`) — cho phép lưu file ra máy kể cả khi đã bấm *Stop seeding*. Nếu chưa đủ thì ném `404 FILE_NOT_AVAILABLE`. |

---

## 4. Đánh giá Tốc độ tải: Client-Server vs. P2P (`BenchmarkService`)

File: [`peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/BenchmarkService.java`](../peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/BenchmarkService.java)

Thực hiện phép đo thực nghiệm đối chiếu trực tiếp hai kiến trúc theo sách giáo khoa **Kurose & Ross — Chapter 2, Section 2.2.3** ngay trên Dashboard (`POST /api/node/benchmark`):

| Phương thức | Vai trò & Cách hoạt động chi tiết |
| :--- | :--- |
| `run(BenchmarkReport.Request request)` | **Điều phối toàn bộ bài đo**: Tạo file nhị phân mẫu ngẫu nhiên (ví dụ `2–8 MB`), tính mã băm chuẩn SHA-256, lần lượt chạy qua từng mốc số lượng người tải đồng thời $N \in \{1, 2, 4, 6\}$ cho cả 2 mô hình **Client-Server** và **P2P Swarm**, tính toán tốc độ trung bình (`MB/s`) và hệ số tăng tốc (`speedup = clientServerMs / p2pMs`), rồi xóa thư mục tạm sau khi đo xong. |
| `measureClientServer(...)` | **Đo mô hình Client-Server truyền thống**: Dựng 1 `ServerSocket` trung tâm có tổng băng thông upload giới hạn bởi `BandwidthLimiter(uploadBytesPerSec)`. Cho $N$ luồng Client kết nối TCP đồng thời tải toàn bộ file và kiểm tra SHA-256. Vì 1 Server phải chia sẻ băng thông cho $N$ kết nối nên thời gian hoàn thành tăng tuyến tính theo $N$ ($D_{cs} \approx \frac{N \cdot F}{u_s}$). |
| `measureP2PSwarm(...)` | **Đo mô hình Hybrid P2P (BitTorrent-Lite)**: Dựng 1 `InMemoryBenchmarkTracker`, 1 Seeder ban đầu (`PeerTcpServer`) và $N$ Peer Servents (mỗi peer đều có cả `PeerTcpServer` để upload và `ParallelDownloadManager` để tải song song các chunk 128 KB, với cùng trần upload `BandwidthLimiter`). Ngay khi một peer tải và kiểm chứng SHA-256 xong 1 chunk, nó lập tức báo Tracker và upload chunk đó cho các peer khác, giúp tổng băng thông toàn mạng tăng theo $N$. |
| `latest()` / `isRunning()` | **Truy vấn kết quả gần nhất**: Trả về `BenchmarkReport` vừa chạy xong để hiển thị trên bảng so sánh của React Dashboard (hỗ trợ xuất CSV và copy bảng Markdown). |
