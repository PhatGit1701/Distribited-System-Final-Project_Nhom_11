# Tài liệu Báo cáo & Giải thích Code — Student 1: Central Tracker & Directory Server

## 1. Phạm vi Phụ trách & Đối chiếu Yêu cầu Đề bài

Theo đề bài **Track A: Hybrid P2P File-Sharing System ("BitTorrent-Lite")**:
> **Student 1 — Central Tracker & Directory Server**: *Implements `.torrent` metadata generation (file size, chunk hashes) and a concurrent Tracker server. Tracks active nodes holding specific file chunks and prunes dead peers via periodic soft-state heartbeats.*

| Yêu cầu trong Đề bài / Giáo trình | Trạng thái | Vị trí cài đặt trong Code hiện tại |
| :--- | :---: | :--- |
| Cắt file thành các chunk kích thước cố định (`256 KiB`), tính mã băm `SHA-256` từng chunk để sinh `.torrent` metadata | **Đạt 100%** | `TorrentMetadata.java`, `TorrentGenerator.java`, `Hashing.java` |
| Central Tracker & Directory Server xử lý đồng thời nhiều Peer đăng ký và truy vấn danh mục file | **Đạt 100%** | `TrackerController.java`, `TrackerService.java` (`ConcurrentHashMap`) |
| Theo dõi chính xác danh sách các Peer đang online giữ từng chunk cụ thể của mỗi file (Swarm & Chunk Availability) | **Đạt 100%** | `TrackerService.heartbeat()`, `TrackerService.swarm()`, `TrackerService.availability()` |
| Cơ chế **Soft-State Heartbeats**: Tự động loại bỏ các Peer bị tắt đột ngột / mất kết nối (dead peers) khi quá hạn TTL | **Đạt 100%** | `TrackerService.scheduledPrune()` (`@Scheduled` mỗi 5s, TTL = 20s) + lọc `isAlive()` ngay khi đọc |

**Liên hệ Lý thuyết Hệ thống Phân tán (Lecture 01, 02, 04 & Chapter 2 Sec. 2.2.3)**:
- Mô hình **Hybrid P2P (Kiến trúc Lai)**: Khắc phục điểm yếu nghẽn cổ chai băng thông của Client-Server thuần túy vì **Tracker chỉ lưu chỉ mục metadata và địa chỉ IP:Port của các Peer** (Control Plane), tuyệt đối **không lưu hay truyền nội dung file** (Data Plane diễn ra trực tiếp giữa các Peer).
- Thiết kế **Soft-State (Trạng thái mềm)**: Trạng thái online của một Peer trên Tracker có thời hạn sống (`TTL = 20 giây`). Nếu Peer không gửi nhịp tim (`heartbeat`) định kỳ để làm mới, Tracker tự động thu hồi trạng thái mà không cần giao thức bắt tay đóng kết nối phức tạp khi Peer bị crash hoặc rớt mạng.

---

## 2. Sơ đồ Kiến trúc & Luồng Hoạt động của Student 1

```mermaid
sequenceDiagram
    participant P1 as Peer 1 (Seeder)
    participant TG as TorrentGenerator (common)
    participant TR as TrackerService (tracker-server)
    participant P2 as Peer 2 (Leecher)

    Note over P1,TG: 1. Tạo Metadata .torrent
    P1->>TG: generate(file, 256 KiB, trackerUrl)
    TG-->>P1: TorrentMetadata (fileId, fileSize, chunkHashes[])

    Note over P1,TR: 2. Đăng ký Torrent lên Directory
    P1->>TR: POST /api/tracker/torrents (metadata + IP:Port)
    TR->>TR: Lưu torrents[fileId] & khởi tạo swarms[fileId][peer1] (đủ 100% chunks)

    Note over P1,TR: 3. Soft-state Heartbeat định kỳ (mỗi 5 giây)
    P1->>TR: POST /api/tracker/heartbeat (availableChunks, lastHeartbeat = now)

    Note over P2,TR: 4. Leecher tìm File & khám phá Swarm
    P2->>TR: GET /api/tracker/torrents
    TR-->>P2: Danh sách TorrentMetadata
    P2->>TR: GET /api/tracker/swarm/{fileId}
    TR->>TR: Lọc các Peer còn sống (now - lastHeartbeat <= 20s)
    TR-->>P2: Danh sách PeerNodeInfo (IP, tcpPort, availableChunks)

    Note over TR: 5. Tác vụ nền @Scheduled (mỗi 5 giây)
    TR->>TR: pruneDeadPeers() xóa mọi Peer quá 20s không gửi heartbeat
```

---

## 3. Danh sách các File Code thuộc Phụ trách của Student 1

| Module | Đường dẫn File | Vai trò chính |
| :--- | :--- | :--- |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/Hashing.java` | Tiện ích băm mật mã `SHA-256` và định danh `fileId` cố định cho mỗi file. |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/TorrentMetadata.java` | Cấu trúc dữ liệu bất biến (Java `record`) biểu diễn thông tin `.torrent` và kiểm tra tính hợp lệ dữ liệu. |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/TorrentGenerator.java` | Đọc luồng file theo từng khối `256 KiB`, tính danh sách `chunkHashes`, ghi/đọc file `metadata.torrent.json`. |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/HeartbeatRequest.java` | Bản tin JSON Peer gửi lên Tracker định kỳ (gồm `availableChunks` và sự kiện vòng đời `started`/`completed`/`stopped`). |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/PeerNodeInfo.java` | Thông tin một Peer đang hoạt động trong Swarm kèm mốc thời gian `lastHeartbeat`. |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/SwarmAvailability.java` | Thống kê số lượng nguồn hiện có cho từng chunk (`availability[]`) và danh sách chunk mất nguồn (`unavailableChunks[]`). |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/TrackerApplication.java` | Điểm khởi chạy Spring Boot của Central Tracker (mặc định cổng `8080`), bật `@EnableScheduling` và cung cấp `Clock` chuẩn UTC. |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/controller/TrackerController.java` | Tầng REST API nhận HTTP requests từ các Peer nodes. |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/service/TrackerService.java` | Trái tim của Student 1: Quản lý đồng thời danh mục Torrent, trạng thái Swarm và dọn dẹp Dead Peers. |

---

## 4. Giải thích Chi tiết Từng Class & Từng Hàm trong Code

### 4.1. Tạo `.torrent` Metadata (`Hashing`, `TorrentMetadata`, `TorrentGenerator`)

1. **`Hashing.java`**:
   - `sha256(byte[] bytes)`: Sử dụng `MessageDigest.getInstance("SHA-256")` của JDK kết hợp `HexFormat.of().formatHex(...)` để sinh chuỗi hex 64 ký tự chữ thường.
   - `fileId(String fileName, long fileSize, int chunkSize)`: Sinh mã định danh duy nhất cho torrent bằng `SHA-256(fileName + fileSize + chunkSize)`.

2. **`TorrentMetadata.java`**:
   - Hằng số mặc định: `DEFAULT_CHUNK_SIZE = 262144` (`256 KiB`), `MAX_CHUNK_SIZE = 16 MiB`, `MAX_CHUNKS = 100,000`.
   - **Compact Constructor kiểm tra an toàn**:
     - Chặn tấn công Path Traversal trong `fileName` (cấm `/`, `\`, `:`, `..`, ký tự điều khiển).
     - Kiểm tra công thức số lượng chunk: nếu `fileSize == 0` thì `totalChunks == 0`, ngược lại `totalChunks == 1 + (fileSize - 1) / chunkSize`.
     - Đảm bảo `chunkHashes.size() == totalChunks` và mọi phần tử đều đúng chuẩn SHA-256 hex (`[0-9a-f]{64}`), sau đó bọc bất biến bằng `List.copyOf(chunkHashes)`.
   - `chunkLength(int index)`: Tính độ dài byte chính xác của chunk thứ `index`. Các chunk đầu dài đúng `chunkSize` (`256 KiB`), riêng **chunk cuối cùng** có thể ngắn hơn: `Math.min(chunkSize, fileSize - index * chunkSize)`.

3. **`TorrentGenerator.java`**:
   - `generate(Path file, int chunkSize, String trackerUrl)`:
     - Mở `InputStream` đọc tuần tự từng khối `input.readNBytes(chunkSize)` (không nạp toàn bộ file lớn vào RAM cùng lúc, tránh tràn bộ nhớ `OutOfMemoryError`).
     - Với mỗi khối đọc được, tính ngay `Hashing.sha256(chunk)` đưa vào danh sách `hashes`.
     - Kiểm tra `bytesRead == size` để phát hiện trường hợp file bị chỉnh sửa ngay trong lúc đang băm.
     - Trả về đối tượng `TorrentMetadata` hoàn chỉnh.
   - `write(TorrentMetadata, Path)` & `read(Path)`: Lưu và khôi phục metadata dưới dạng file JSON tường minh (`metadata.torrent.json`), giới hạn kích thước đọc tối đa `8 MiB` để chống tấn công làm cạn bộ nhớ.

---

### 4.2. Quản lý Danh mục & Swarm Đồng thời (`TrackerService.java`)

`TrackerService` lưu trữ toàn bộ trạng thái trong RAM bằng **2 cấu trúc dữ liệu an toàn đa luồng (Thread-safe)** mà không cần Database ngoài:
- `ConcurrentHashMap<String, TorrentMetadata> torrents`: Ánh xạ `fileId -> TorrentMetadata`.
- `ConcurrentHashMap<String, ConcurrentHashMap<String, PeerNodeInfo>> swarms`: Ánh xạ 2 tầng `fileId -> (peerId -> PeerNodeInfo)`.

#### Chi tiết từng phương thức trong `TrackerService`:

1. **`validateEndpoint(String peerId, String address, int port)`**:
   - Kiểm tra định dạng `peerId` (`[a-zA-Z0-9_-]{1,128}`), địa chỉ IP/host hợp lệ và `port` nằm trong `[1..65535]`. Nếu sai ném `IllegalArgumentException` (được `ApiErrors` chuyển thành HTTP `400 Bad Request`).

2. **`register(TorrentMetadata metadata, String peerId, String username, String ipAddress, int tcpPort)`**:
   - Đánh dấu `synchronized` để chống race condition khi 2 Peer cùng đăng ký một `fileId` tại cùng một thời điểm.
   - Kiểm tra xung đột: nếu `fileId` đã tồn tại trên Tracker nhưng nội dung `chunkHashes` khác với bản đã lưu (`!existing.equals(metadata)`), ném lỗi `409 CONFLICT` để bảo vệ tính toàn vẹn danh mục.
   - Lưu `torrents.put(metadata.fileId(), metadata)`.
   - Tạo tập chỉ số đầy đủ từ `0 .. totalChunks - 1` và gọi luôn `heartbeat(..., event = "started")` để ghi nhận Peer vừa publish chính là **Seeder đầu tiên** trong Swarm.

3. **`list()` & `get(String fileId)`**:
   - `list()`: Trả về toàn bộ danh sách file hiện có trên hệ thống, sắp xếp ổn định theo `fileName` rồi đến `fileId`.
   - `get(String fileId)`: Tìm torrent theo `fileId`; nếu không tồn tại thì ném `404 TORRENT_NOT_FOUND`.

4. **`heartbeat(HeartbeatRequest r)`**:
   - Xử lý bản tin nhịp tim định kỳ từ các Peer gửi lên:
     1. Kiểm tra `fileId` có tồn tại và mọi chỉ số trong `availableChunks` phải nằm trong `[0, totalChunks)`.
     2. Kiểm tra `event` hợp lệ (`null`, `"started"`, `"completed"`, hoặc `"stopped"`). Nếu `event == "completed"` thì bắt buộc Peer phải nắm giữ đủ 100% số chunk (`availableChunks.size() == totalChunks`).
     3. **Xử lý rời Swarm chủ động (`"stopped"`)**: Khi Peer bấm *Stop seeding*, *Delete local* hoặc tắt ứng dụng một cách bình thường, nó gửi `event = "stopped"`. Tracker gọi ngay `swarm.remove(r.peerId())` để xóa tức thì Peer đó khỏi Swarm mà không cần chờ hết 20 giây TTL (trong khi `torrents.get(fileId)` vẫn giữ nguyên cho các Peer khác tiếp tục chia sẻ).
     4. **Làm mới Soft-state**: Với các nhịp tim thông thường, Tracker tạo bản ghi `PeerNodeInfo` mới mang dấu thời gian hiện tại `Instant now = clock.instant()` và cập nhật nguyên tử vào `swarm.put(r.peerId(), info)`.

5. **`swarm(String fileId)`**:
   - Trả về danh sách các Peer đang hoạt động của một file.
   - **Cơ chế lọc kép (Read-time filtering)**: Ngay lúc đọc, hàm gọi `.filter(this::isAlive)` để loại bỏ ngay lập tức bất kỳ Peer nào đã quá hạn TTL dù luồng quét định kỳ chưa kịp chạy tới, đảm bảo Leecher luôn nhận được danh sách Peer tươi mới nhất.

6. **`availability(String fileId)`**:
   - Duyệt qua tất cả các active peers của `fileId`, cộng dồn mảng đếm `int[] counts = new int[metadata.totalChunks()]`.
   - Trả về `SwarmAvailability(fileId, availability, unavailable)` cho biết mỗi chunk hiện đang có bao nhiêu Peer nắm giữ và những chunk nào đang có `0` nguồn (`unavailableChunks`) để giao diện và Downloader cảnh báo kịp thời.

7. **`scheduledPrune()` & `pruneDeadPeers()` & `isAlive(PeerNodeInfo)`**:
   - `isAlive(peer)`: Kiểm tra `Duration.between(peer.lastHeartbeat(), clock.instant()) <= peerTtl` (mặc định `peerTtl = 20 giây`).
   - `scheduledPrune()`: Được Spring gọi tự động mỗi `5000 ms` (`@Scheduled(fixedDelayString = "${tracker.swarm.prune-ms:5000}")`).
   - `pruneDeadPeers()`: Duyệt qua mọi Swarm, nếu thấy `!isAlive(current)` thì xóa bằng thao tác nguyên tử **`swarm.remove(entry.getKey(), current)`** (2 tham số: chỉ xóa nếu giá trị trong Map vẫn đúng là bản ghi `current` cũ — nếu đúng mili-giây đó Peer vừa kịp gửi một heartbeat mới vào Map thì `current` đã khác nên lệnh `remove` sẽ tự động bỏ qua, **không bao giờ xóa nhầm Peer vừa sống lại!**).

---

## 5. Đặc tả REST API của Tracker & Kiểm thử Tự động

### Bảng REST Endpoints (`TrackerController.java`)

| HTTP Method | Endpoint | Chức năng |
| :---: | :--- | :--- |
| `POST` | `/api/tracker/torrents?peerId=...&username=...&ipAddress=...&tcpPort=...` | Đăng ký `.torrent` metadata mới và thêm Seeder đầu tiên vào Swarm (`201 Created`). |
| `GET` | `/api/tracker/torrents` | Lấy danh sách toàn bộ file trong Directory. |
| `GET` | `/api/tracker/torrents/{fileId}` | Lấy chi tiết metadata (kích thước chunk, mảng SHA-256) của 1 file. |
| `POST` | `/api/tracker/heartbeat` | Gửi heartbeat cập nhật danh sách `availableChunks` hoặc báo rời Swarm (`"stopped"`). |
| `GET` | `/api/tracker/swarm/{fileId}` | Lấy danh sách các Peer đang online giữ chunk của `fileId`. |
| `GET` | `/api/tracker/availability/{fileId}` | Thống kê số lượng bản sao hiện có của từng chunk trong Swarm. |

### Kiểm thử chứng minh (`CommonTest.java` & `TrackerIntegrationTest.java`)
- Chạy lệnh: `mvn -pl common,tracker-server test`
- `CommonTest`: Kiểm chứng chia chunk cho cả file rỗng, file nhỏ hơn 1 chunk, file chia lẻ chunk cuối, và phát hiện sai lệch SHA-256.
- `TrackerIntegrationTest`: Dùng `MutableClock` giả lập trôi thời gian quá 20 giây để chứng minh `pruneDeadPeers()` tự động loại bỏ chính xác Peer chết và giữ lại Peer còn gửi heartbeat.

---

## 6. Câu hỏi Vấn đáp Thường gặp cho Student 1

1. **Hỏi: Tại sao Tracker dùng `ConcurrentHashMap` và lệnh `swarm.remove(key, current)` 2 tham số thay vì `swarm.remove(key)` 1 tham số?**
   - **Trả lời**: Vì nhiều luồng HTTP heartbeat từ các Peer và luồng nền `@Scheduled pruneDeadPeers()` chạy song song cùng lúc. Nếu luồng dọn dẹp vừa kiểm tra thấy `current` hết hạn, nhưng đúng tích tắc sau Peer gửi heartbeat mới ghi đè `PeerNodeInfo` mới vào Map, thì `remove(key)` 1 tham số sẽ xóa mất bản ghi mới. Dùng `remove(key, current)` (so sánh-và-xóa nguyên tử của `ConcurrentHashMap`) đảm bảo chỉ xóa khi bản ghi chưa bị cập nhật mới.

2. **Hỏi: Tracker có lưu file thật không? Nếu Tracker khởi động lại (vì lưu trên RAM) thì các file đang chia sẻ có bị mất khỏi Directory không?**
   - **Trả lời**: Tracker tuyệt đối chỉ lưu metadata (`.torrent`), không lưu dữ liệu file. Khi Tracker khởi động lại, RAM trống nhưng các Peer đang chạy vẫn gửi heartbeat mỗi 5 giây: khi nhận mã `404` từ Tracker, Peer tự động gọi lại `register()` đẩy metadata từ đĩa cục bộ lên lại Tracker, giúp Directory tự phục hồi hoàn toàn (Self-healing soft-state).

3. **Hỏi: Khác biệt giữa Peer tắt bình thường (Graceful Stop / Stop Seeding) và Peer bị sập nguồn / mất mạng (Crash) trên Tracker là gì?**
   - **Trả lời**: Khi tắt bình thường hoặc bấm *Stop seeding*, Peer gửi heartbeat với `event = "stopped"` nên Tracker xóa Peer khỏi Swarm **ngay tức thì (0 ms)**. Khi Peer bị crash đột ngột không kịp gửi tin nhắn, cơ chế **Soft-State TTL (20 giây)** và `scheduledPrune()` (mỗi 5 giây) sẽ tự động phát hiện và dọn sạch Peer chết đó khỏi Swarm.
