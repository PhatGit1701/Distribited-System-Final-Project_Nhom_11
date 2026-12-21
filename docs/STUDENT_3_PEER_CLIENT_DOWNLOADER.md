# Tài liệu Báo cáo & Giải thích Code — Student 3: Multithreaded Peer Client ("Leecher / Downloader")

## 1. Phạm vi Phụ trách & Đối chiếu Yêu cầu Đề bài

Theo đề bài **Track A: Hybrid P2P File-Sharing System ("BitTorrent-Lite")**:
> **Student 3 — Multithreaded Peer Client ("Leecher/Downloader")**: *Queries the tracker for active peers, opens parallel connections to multiple peer servers to fetch different chunks simultaneously, verifies chunk integrity, and reassembles the complete file. Handles peer disconnection by transparently switching to another peer.*

| Yêu cầu trong Đề bài / Giáo trình | Trạng thái | Vị trí cài đặt trong Code hiện tại |
| :--- | :---: | :--- |
| Truy vấn Tracker để lấy metadata `.torrent` và danh sách các Active Peers trong Swarm | **Đạt 100%** | `HttpTrackerClient.java`, `TrackerGateway.java` |
| Mở **nhiều kết nối TCP song song (5 worker threads)** tới nhiều Peer servers khác nhau để tải các chunk khác nhau cùng lúc | **Đạt 100%** | `ParallelDownloadManager.java` (`Executors.newFixedThreadPool(5)` + `pollBest()`) |
| Chiến lược chọn Chunk & chọn Peer thông minh: **Rarest-First** + **Phân tải đều đa nguồn** (ưu tiên Peer rảnh, Partial Peers & Least-Assigned Round-Robin) | **Đạt 100%** | `Session.initialize()` & `Session.pollBest()` trong `ParallelDownloadManager.java` |
| Kiểm tra toàn vẹn dữ liệu từng chunk bằng **SHA-256** và ghép file hoàn chỉnh đúng vị trí byte (`Positional Write`) | **Đạt 100%** | `Session.work()` (`Hashing.sha256(data)`) + `ChunkStore.writeVerified(index, data)` |
| **Chịu lỗi trong suốt (Transparent Failover)**: Khi 1 Peer ngắt kết nối, timeout, `CHOKED`, hoặc gửi sai mã hash $\rightarrow$ đặt cooldown cho Peer lỗi, đẩy chunk lại vào hàng đợi và tự động chuyển sang tải từ Peer khác | **Đạt 100%** | Khối `catch (IOException)` trong `Session.work()` + `cooldowns` + `failoverHistory` |
| Thực nghiệm đánh giá tốc độ **Client-Server vs. P2P (Chapter 2, Sec. 2.2.3 & Lab Prob. 18)** và giao diện trực quan hóa quá trình tải từng chunk | **Đạt 100%** | `BenchmarkService.java`, `NodeDashboardService.java`, `NodeEventHub.java`, React UI (`App.jsx`) |

---

## 2. Sơ đồ Luồng Tải Song song Đa nguồn & Tự động Chuyển nguồn (Failover)

```mermaid
sequenceDiagram
    participant L as Leecher (ParallelDownloadManager)
    participant T as Central Tracker
    participant P1 as Peer Server 1
    participant P2 as Peer Server 2
    participant S as ChunkStore (Đĩa cục bộ)

    L->>T: 1. GET /api/tracker/torrents/{fileId} & /swarm/{fileId}
    T-->>L: Metadata (chunkHashes[]) + Danh sách [Peer 1, Peer 2, ...]
    L->>L: 2. Sắp xếp chunk thiếu theo Rarest-First vào hàng đợi

    par 5 Luồng Worker tải song song từ nhiều Peer
        L->>P1: Worker 1: TCP HANDSHAKE + REQUEST_CHUNK(#0)
        L->>P2: Worker 2: TCP HANDSHAKE + REQUEST_CHUNK(#1)
        P2-->>L: OK_DATA(#1, bytes)
        L->>L: Kiểm tra SHA-256(#1) == khớp!
        L->>S: writeVerified(1, bytes) tại offset = 1 * chunkSize
        L->>T: Heartbeat báo đã có chunk #1 (vừa tải vừa làm Seeder ngay!)
    and Xử lý sự cố (Transparent Failover)
        P1--xL: Mất kết nối / Timeout / CHOKED / Sai SHA-256!
        L->>L: Đặt Cooldown cho Peer 1, ghi Failover History, trả #0 về đầu hàng đợi
        L->>P2: Worker tự động chuyển sang Peer 2: REQUEST_CHUNK(#0)
        P2-->>L: OK_DATA(#0, bytes) -> SHA-256 khớp!
        L->>S: writeVerified(0, bytes) tại offset = 0
    end
```

---

## 3. Danh sách các File Code thuộc Phụ trách của Student 3

| Module | Đường dẫn File | Vai trò chính |
| :--- | :--- | :--- |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/client/TrackerGateway.java` & `HttpTrackerClient.java` | Giao tiếp HTTP với Tracker để lấy danh mục file, metadata, danh sách Swarm và gửi heartbeat. |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/ParallelDownloadManager.java` | Trái tim của Student 3: Điều phối 5 luồng tải TCP song song, chọn chunk/peer tối ưu, xác minh SHA-256, ghép file và tự động failover. |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/model/ChunkDownloadState.java` & `DownloadSettings.java` | Trạng thái chi tiết từng chunk (`PENDING`, `DOWNLOADING`, `VERIFYING`, `COMPLETED`, `FAILED_RETRYING`, nguồn tải, thời gian `ms`, lịch sử failover) và cấu hình timeout. |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/NodeDashboardService.java` & `NodeEventHub.java` | Quản lý phiên tải bất đồng bộ cho giao diện Web, chặn tải khi `availability = 0` và phát sự kiện thời gian thực qua WebSocket (`/ws`). |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/BenchmarkService.java` | Thực nghiệm đo và chứng minh tốc độ tải **P2P nhanh hơn Client-Server** theo công thức sách giáo khoa **Kurose & Ross — Sec. 2.2.3**. |
| `peer-node` | `peer-node/frontend/src/App.jsx` & `model.mjs` | Giao diện **Swarm Dashboard** hiển thị trực quan **Chunk Matrix**, nguồn tải của từng chunk, bảng Benchmark và log nhận/gửi file. |

---

## 4. Giải thích Chi tiết Từng Class & Từng Hàm trong Code

### 4.1. Giao tiếp với Tracker (`HttpTrackerClient.java`)

Sử dụng `java.net.http.HttpClient` chuẩn của Java 21 (connect timeout `3s`, request timeout `5s`):
- `list()` / `cachedList()`: Lấy danh sách `.torrent` trên Tracker và lưu bản đệm để UI vẫn hiển thị mượt nếu mạng chập chờn.
- `metadata(String fileId)`: Tải thông tin chi tiết `.torrent` (kích thước file, kích thước chunk, danh sách mã băm chuẩn `chunkHashes`).
- `swarm(String fileId)`: Truy vấn danh sách `PeerNodeInfo` (IP, cổng TCP, tập `availableChunks`) đang online cho file đó.
- `heartbeat(HeartbeatRequest)`: Báo cáo tập chunk đang sở hữu lên Tracker. Nếu Tracker trả lỗi mạng hoặc HTTP lỗi, tự động bọc thành `TrackerException` rõ mã lỗi để tầng Downloader xử lý an toàn.

---

### 4.2. Bộ Tải Song song Đa nguồn & Chịu lỗi (`ParallelDownloadManager.java`)

Đây là lớp quan trọng nhất của Student 3. Khi gọi `download(String fileId, BooleanSupplier cancellation)`:

#### Bước 1 — Chuẩn bị phiên tải (`download` & `Session.initialize`)
1. Gọi `tracker.metadata(fileId)` lấy `.torrent` metadata và đối chiếu đúng `fileId`.
2. Gọi `store.prepare(metadata)` để mở/tạo file đích `content.bin` trên đĩa (nếu trước đó đã tải dở một số chunk trên đĩa, `initialize()` tự động nhận diện `file.hasChunk(i) == true`, đánh dấu `COMPLETED` ngay và **chỉ đưa những chunk còn thiếu vào hàng đợi `missing`** — hỗ trợ *Resume* cực kỳ hiệu quả!).
3. **Xoay vòng điểm bắt đầu (`rotationOffset`) + Chiến lược Rarest-First**:
   - Xoay vòng danh sách chunk thiếu dựa theo băm của `peerId` để khi nhiều Leecher cùng bấm tải một lúc, mỗi Leecher ưu tiên lấy các vùng chunk khác nhau từ Seeder gốc rồi lập tức trao đổi chéo cho nhau.
   - Sắp xếp `missing` tăng dần theo số lượng Peer đang sở hữu chunk đó trong Swarm (**Rarest-First**): chunk nào ít người giữ nhất được ưu tiên tải trước để tránh nguy cơ chunk hiếm bị mất nguồn khi Peer đó thoát mạng.

#### Bước 2 — Thuật toán Chọn Cặp `(Chunk, Peer)` Tối ưu Đa nguồn (`Session.pollBest()`)
Thay vì để mọi luồng dồn vào xin 1 Peer duy nhất, hàm `pollBest()` (đồng bộ qua khóa `selection`) duyệt hàng đợi `queue` và chọn ứng viên `PeerNodeInfo` tốt nhất dựa trên 3 tiêu chí ưu tiên liên tiếp:
1. **Bỏ qua chính mình và Peer đang bị phạt (`cooldowns`)**: Chỉ xét các Peer khác có `tcpPort` hợp lệ, có giữ chunk `idx`, và đã hết thời gian phạt `cooldown`.
2. **Tiêu chí 1 — Ít kết nối đang tải nhất (`loads`)**: Peer nào đang rảnh (`load == 0`) được chọn ngay để tận dụng tối đa băng thông song song của tất cả các máy trong mạng.
3. **Tiêu chí 2 — Ưu tiên Partial Peers (`availableChunks().size()`)**: Nếu cùng rảnh, ưu tiên tải từ các Leecher khác đang giữ một phần file trước để giảm tải cho Seeder gốc.
4. **Tiêu chí 3 — Chia đều xoay vòng (`assignedCounts`)**: Trên môi trường mạng LAN/localhost tốc độ rất nhanh khiến `load` về `0` liên tục, bộ đếm tổng số chunk đã giao `assignedCounts` đảm bảo các chunk được **phân phối đồng đều cho tất cả các Peer** (ví dụ có 3 Seeder giữ file 6 chunks thì mỗi Seeder sẽ phục vụ đúng 2 chunks!).

#### Bước 3 — 5 Luồng Worker Tải Song song, Xác minh SHA-256 & Ghép File (`Session.work()` & `fetch()`)
`download()` khởi chạy **5 luồng `peer-download-worker`** chạy hàm `session.work()` đồng thời:
1. Lấy cặp `(index, peer)` từ `pollBest()` và chuyển trạng thái chunk sang `DOWNLOADING`.
2. **`fetch(index, peer)`**:
   - Mở `Socket` TCP tới `peer.ipAddress() : peer.tcpPort()` với `connectTimeout = 3s`, `readTimeout = 5s`.
   - Lưu socket vào tập `sockets` để nếu người dùng bấm *Cancel*, hàm `stop()` đóng socket ngay lập tức mà không phải chờ hết timeout.
   - Gửi khung nhị phân `Handshake` kèm `ChunkRequest(fileId, index, uploadedBytes)`.
   - Đọc `WireCodec.Response`: kiểm tra mã trạng thái phải là `OK_DATA (0x10)`, đúng `chunkIndex` và đúng chiều dài byte `metadata.chunkLength(index)`.
3. **Kiểm tra toàn vẹn SHA-256**:
   - Chuyển trạng thái sang `VERIFYING`, tính `String hash = Hashing.sha256(data)`.
   - So sánh với mã chuẩn `metadata.chunkHashes().get(index)` trong `.torrent`. Nếu lệch dù chỉ 1 bit $\rightarrow$ ném ngay `IOException("SHA-256 mismatch")` (tuyệt đối không ghi xuống đĩa!).
4. **Ghi ghép file đúng vị trí (`Positional Reassembly`) & Quảng bá ngay lên Swarm**:
   - Gọi `file.writeVerified(index, data)`: vì các chunk hoàn thành không theo thứ tự `0, 1, 2...` khi tải song song, `FileChannel.write(buffer, index * chunkSize)` ghi thẳng khối byte vào đúng vị trí offset của nó trong `content.bin` để ghép thành file hoàn chỉnh chính xác 100%.
   - Ghi nhận đóng góp `policy.recordContribution(peer.peerId(), data.length)` cho thuật toán Tit-for-Tat.
   - Gọi ngay `advertise(file)` gửi heartbeat lên Tracker: **ngay khi vừa tải xong chunk đầu tiên, Leecher lập tức trở thành người chia sẻ chunk đó cho các Leecher khác!**

#### Bước 4 — Xử lý Sự cố & Tự động Chuyển sang Peer khác (`Transparent Failover`)
Khi `fetch()` hoặc kiểm tra `SHA-256` ném ra bất kỳ `IOException` nào (Peer tắt máy đột ngột, đứt cáp/reset kết nối, hết timeout, bị `CHOKED`, hoặc gửi dữ liệu hỏng):
1. Trong khối `finally`, giảm `loads` của Peer đó về lại bình thường.
2. Trong khối `catch (IOException e)`:
   - Đặt **thời gian cách ly tạm thời (`cooldown`)** cho Peer vừa lỗi (`cooldowns.put(peer.peerId(), now + cooldown)`).
   - Đẩy `index` của chunk bị dở về lại đầu hàng đợi (`queue.offerFirst(index)`).
   - Cập nhật trạng thái chunk sang `FAILED_RETRYING` kèm dòng lịch sử vào `failoverHistory` (ví dụ: `"WARN: peer-1 (127.0.0.1:6881) failed: Connection reset; switching peer"`).
   - Vòng lặp tiếp tục chạy ngay: `pollBest()` thấy `peer-1` đang trong thời gian `cooldown` nên **tự động chọn `peer-2` hoặc `peer-3`** để tải lại chunk đó một cách trong suốt, người dùng không bị gián đoạn quá trình tải!
3. **Bảo vệ chống treo khi mất toàn bộ Seeder (`availability = 0`)**:
   - Trước khi bắt đầu tải trên giao diện Web, `NodeDashboardService.start()` kiểm tra danh sách Swarm: nếu có chunk nào không có bất kỳ Peer online nào nắm giữ (`availability = 0`), hệ thống chặn ngay và báo rõ lý do.
   - Nếu đang tải giữa chừng mà tất cả các Seeder đều tắt máy cùng lúc khiến `hasRemoteSourceForRemaining() == false` liên tục quá **8 giây**, vòng lặp điều phối tự động dừng phiên tải và báo lỗi rõ ràng thay vì treo vô hạn.

---

### 4.3. Thực nghiệm Chứng minh Tốc độ P2P vs. Client-Server (`BenchmarkService.java`)

Liên hệ trực tiếp công thức toán học trong **Kurose & Ross — Chapter 2, Section 2.2.3**:
- Thời gian phân phối file kích thước $F$ cho $N$ người tải khi Server có băng thông upload $u_s$ và mỗi Peer có băng thông upload $u_i$:
  - **Client-Server**: $D_{cs} \ge \max\left\{\frac{N \cdot F}{u_s}, \frac{F}{d_{\min}}\right\}$ (tăng tuyến tính theo $N$ do nghẽn cổ chai tại 1 Server duy nhất).
  - **P2P (BitTorrent-Lite)**: $D_{p2p} \ge \max\left\{\frac{F}{u_s}, \frac{F}{d_{\min}}, \frac{N \cdot F}{u_s + \sum_{i=1}^{N} u_i}\right\}$ (tổng băng thông upload tăng theo số lượng Peer tham gia!).
- `BenchmarkService` cung cấp cả **2 chế độ đo TCP thực tế có kiểm tra SHA-256**:
  1. **`runLiveSwarm(fileId)` (Live Online Peers)**: Tải thực tế file đang chọn từ **1 nguồn duy nhất** so với **tải song song từ tất cả các Peer đang bật của bạn**, thống kê rõ mỗi Peer đã đóng góp bao nhiêu chunk.
  2. **`run(Request)` (Scalability Lab $N = 1, 2, 4, 6$)**: Khởi tạo tự động 1 Server / Seeder và $N$ Peer Servents có giới hạn băng thông `BandwidthLimiter`, xuất bảng kết quả ra CSV / Markdown để đưa trực tiếp vào báo cáo đồ án.

---

## 5. Kiểm thử Tự động chứng minh cho Student 3

- Chạy lệnh: `mvn -pl peer-node -Dtest=ParallelDownloadManagerTest,BenchmarkServiceTest test`
- Các bài test tiêu biểu trong `ParallelDownloadManagerTest.java` (18 kịch bản):
  - `usesFiveConcurrentConnectionsAndPositionalWrites`: Dùng `CountDownLatch(5)` chứng minh mở đúng **5 kết nối TCP song song** và ghép file lẻ byte chính xác tuyệt đối.
  - `distributesChunksAcrossAvailablePeersInsteadOfSinglePeer`: Chứng minh với 3 Seeder giữ file 6 chunks, Downloader chia đều mỗi Seeder tải đúng 2 chunks.
  - `prioritizesRareChunkBeforeCommonChunks`: Chứng minh chunk hiếm (chỉ 1 Peer giữ) luôn được tải ngay trong đợt đầu tiên.
  - `failsOverToAnotherPeerWithoutAdvertisingBadChunk`: Kiểm thử cả 5 lỗi (`disconnect`, `corrupt` sai SHA-256, `choked`, `wrong-index`, `truncated`) — tất cả đều tự động chuyển sang Peer tốt và tải thành công 100%, không bao giờ quảng bá chunk hỏng lên Tracker.
  - `restartResumesOnlyMissingChunksAndNeverAnnouncesPartialCompletion`: Chứng minh khi hủy tải giữa chừng rồi tải lại, chỉ tải tiếp những chunk còn thiếu.
- `BenchmarkServiceTest.java`: Chứng minh bằng truyền tải TCP thực tế rằng ở $N = 4$, tốc độ P2P Swarm vượt trội rõ rệt so với Client-Server.

---

## 6. Câu hỏi Vấn đáp Thường gặp cho Student 3

1. **Hỏi: Khi 5 luồng tải song song hoàn thành các chunk theo thứ tự ngẫu nhiên (ví dụ chunk `#4` xong trước chunk `#0`), làm sao ghép chúng lại thành file gốc không bị xáo trộn thứ tự?**
   - **Trả lời**: Mỗi chunk có kích thước cố định `chunkSize` (`256 KiB`), nên vị trí byte bắt đầu của chunk thứ `index` trong file luôn xác định trước bằng công thức `offset = (long) index * chunkSize`. Hàm `ChunkStore.writeVerified` sử dụng `FileChannel.write(ByteBuffer, offset)` (ghi định vị tuyệt đối — *positional write*) để đặt thẳng khối dữ liệu vào đúng địa chỉ byte đó mà không phụ thuộc thứ tự hoàn thành trước hay sau.

2. **Hỏi: Điều gì xảy ra nếu đang tải chunk `#3` từ `peer-1` được nửa chừng thì `peer-1` bị rút dây mạng hoặc tắt cửa sổ terminal?**
   - **Trả lời**: Socket đọc dữ liệu trong `fetch()` sẽ lập tức nhận `EOFException` / `SocketException` (hoặc hết `readTimeout = 5s`). Luồng Worker bắt ngoại lệ này, đặt `peer-1` vào danh sách tạm nghỉ `cooldowns`, ghi nhận sự kiện vào `failoverHistory`, đẩy chỉ số chunk `#3` về lại đầu hàng đợi `queue`, rồi tự động chọn `peer-2` đang online để tải lại chunk `#3` mà không làm hỏng phiên tải.

3. **Hỏi: Nếu một Peer xấu cố tình sửa nội dung chunk trước khi gửi cho Leecher thì hệ thống xử lý thế nào?**
   - **Trả lời**: Ngay khi nhận xong mảng byte của chunk từ mạng (trước khi ghi xuống đĩa), Worker băm `Hashing.sha256(data)` và so sánh với mã băm gốc `metadata.chunkHashes().get(index)` đã lấy từ `.torrent`. Nếu khác nhau, Worker ném `IOException("SHA-256 mismatch")`, vứt bỏ mảng byte độc hại đó, phạt `cooldown` đối với Peer xấu và chuyển sang tải lại chunk đó từ một Peer trung thực khác.
