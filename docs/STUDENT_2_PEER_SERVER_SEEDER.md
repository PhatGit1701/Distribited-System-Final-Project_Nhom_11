# Tài liệu Báo cáo & Giải thích Code — Student 2: Multithreaded Peer Server ("Seeder / Uploader")

## 1. Phạm vi Phụ trách & Đối chiếu Yêu cầu Đề bài

Theo đề bài **Track A: Hybrid P2P File-Sharing System ("BitTorrent-Lite")**:
> **Student 2 — Multithreaded Peer Server ("Seeder/Uploader")**: *Implements the server side of a peer using the **dispatcher/worker thread model (Fig. 3-3)**. Listens for incoming chunk requests from other peers, reads local disk blocks, and enforces a basic "tit-for-tat" upload throttling policy (Fig. 2-14).*

| Yêu cầu trong Đề bài / Giáo trình | Trạng thái | Vị trí cài đặt trong Code hiện tại |
| :--- | :---: | :--- |
| Kiến trúc đa luồng **Dispatcher / Worker Thread Model (Chapter 3, Sec. 3.1.2, Fig. 3-3)** có giới hạn hàng đợi an toàn | **Đạt 100%** | `PeerTcpServer.java` (`peer-tcp-dispatcher` + `ThreadPoolExecutor` 16 workers, queue 128) |
| Lắng nghe kết nối TCP nhị phân từ các Peer khác, giải mã Handshake & Chunk Request | **Đạt 100%** | `PeerConnectionWorker.java`, `WireCodec.java`, `WireProtocol.java` |
| Đọc/lưu trữ an toàn các khối dữ liệu (disk blocks) và bitfield trạng thái chunk trên đĩa cục bộ | **Đạt 100%** | `ChunkStore.java` (`RandomAccessFile`, `FileChannel`, `BitSet` lưu `bitfield.bin`) |
| Thuật toán **"Tit-for-Tat" Upload Throttling Policy (Chapter 2, Sec. 2.2.3, Fig. 2-14)**: Top-4 Unchoke mỗi 10s + Optimistic Unchoke luân phiên mỗi 30s | **Đạt 100%** | `TitForTatManager.java` + `PeerRuntime.updateChoking()` (`@Scheduled` mỗi 10s) |
| Quản lý vòng đời chia sẻ cục bộ: Ngừng chia sẻ (*Stop Seeding*) và Xóa dữ liệu file cục bộ (*Delete Local*) | **Đạt 100%** | `ChunkStore.StoredFile.stopSharing()`, `ChunkStore.evict()`, `BandwidthLimiter.java` |

**Liên hệ Lý thuyết Hệ thống Phân tán**:
- **Tanenbaum & Van Steen — Chapter 3, Fig. 3-3 (Multithreaded Server: Dispatcher/Worker Model)**: Một luồng **Dispatcher** duy nhất chuyên gọi `ServerSocket.accept()` để nhận kết nối TCP mới nhanh nhất có thể mà không bao giờ bị chặn bởi I/O đĩa hay truyền mạng; sau đó bàn giao `Socket` cho nhóm **Worker Threads** cố định xử lý song song.
- **Kurose & Ross — Chapter 2, Fig. 2-14 (BitTorrent Tit-for-Tat Choking/Unchoking)**: Chống hiện tượng *"Free-riding"* (chỉ tải mà không chịu chia sẻ) bằng cách đo tốc độ đóng góp của từng đối tác trong cửa sổ trượt 10 giây gần nhất để chọn ra **4 Peer đóng góp cao nhất (Top-4 Unchoked)**, kết hợp **1 Peer ngẫu nhiên (Optimistic Unchoke)** mỗi 30 giây để khám phá đối tác mới có băng thông tốt và giúp Peer mới gia nhập mạng có chunk đầu tiên để trao đổi.

---

## 2. Sơ đồ Kiến trúc Dispatcher/Worker & Chính sách Tit-for-Tat

```mermaid
flowchart LR
    Remote["Các Peer khác<br/>(Leechers)"] -- "Kết nối TCP<br/>(HANDSHAKE + REQUEST_CHUNK)" --> Disp["Dispatcher Thread<br/>(peer-tcp-dispatcher)<br/>ServerSocket.accept()"]
    Disp -- "Đẩy vào ArrayBlockingQueue(128)" --> Pool["Worker Thread Pool<br/>(16 luồng peer-upload-worker)<br/>PeerConnectionWorker"]

    Pool -- "1. Kiểm tra mayUpload(peerId)" --> TFT["TitForTatManager<br/>(Top-4 mỗi 10s +<br/>1 Optimistic mỗi 30s)"]
    Pool -- "2. Kiểm tra shareable() &<br/>readChunk(index)" --> Disk["ChunkStore (Đĩa cục bộ)<br/>content.bin + bitfield.bin"]
    Pool -- "3. Phản hồi OK_DATA /<br/>CHOKED / REJECT" --> Remote
```

---

## 3. Danh sách các File Code thuộc Phụ trách của Student 2

| Module | Đường dẫn File | Vai trò chính |
| :--- | :--- | :--- |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/network/PeerTcpServer.java` | Cài đặt mô hình **Dispatcher / Worker Thread** lắng nghe cổng TCP của Peer. |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/network/PeerConnectionWorker.java` | Luồng **Worker** xử lý từng kết nối TCP: kiểm tra Handshake, hỏi `TitForTatManager`, đọc đĩa từ `ChunkStore` và gửi chunk về. |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/TitForTatManager.java` | Cài đặt thuật toán **Tit-for-Tat** (cửa sổ trượt 10s, Top-4 unchoke, 30s optimistic unchoke). |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/repository/ChunkStore.java` | Quản lý đọc/ghi các block đĩa (`content.bin`), trạng thái sở hữu chunk (`bitfield.bin`), cờ chia sẻ (`published`) và phục hồi dữ liệu khi khởi động lại. |
| `peer-node` | `peer-node/src/main/java/vn/nhom11/bittorrent/peer/network/BandwidthLimiter.java` | Bộ điều tiết tốc độ upload theo cơ chế Token-Bucket/Pacing (dùng khi đo thực nghiệm băng thông). |
| `peer-server` | `peer-server/src/main/java/vn/nhom11/bittorrent/peer/PeerServer.java`, `UploadPolicy.java`, `TrackerAnnouncer.java`, `ChunkStore.java` | Module CLI Seeder độc lập từ nhánh Student 2 (cùng sử dụng chung giao thức TCP nhị phân `WireCodec` với `peer-node`). |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/WireProtocol.java` & `WireCodec.java` | Định nghĩa mã lệnh và đóng gói khung dữ liệu nhị phân TCP (Big-Endian framing) dùng chung giữa Uploader (Student 2) và Downloader (Student 3). |

---

## 4. Giải thích Chi tiết Từng Class & Từng Hàm trong Code

### 4.1. Mô hình Dispatcher / Worker (`PeerTcpServer.java`)

Các tham số thiết kế bảo vệ tài nguyên Server:
- `MAX_WORKERS = 16`: Tối đa 16 luồng worker phục vụ đọc đĩa và gửi chunk song song.
- `MAX_QUEUE = 128`: Hàng đợi hữu hạn `ArrayBlockingQueue<>(128)`. Nếu có quá tải đột biến vượt quá `16 + 128` kết nối đồng thời, `AbortPolicy` ném `RejectedExecutionException` và Server đóng kết nối thừa ngay lập tức thay vì tạo vô hạn luồng làm treo JVM.
- `READ_TIMEOUT_MS = 5000`: Đặt `socket.setSoTimeout(5000)` để tránh một client treo làm kẹt vĩnh viễn một luồng worker.

#### Chi tiết từng phương thức trong `PeerTcpServer`:
1. **`start()`**: Mở `ServerSocket`, bind vào `requestedPort` (hỗ trợ cả cổng cố định như `6881` hoặc cổng động `0`), bật cờ `running = true` và khởi chạy luồng nền `"peer-tcp-dispatcher"`.
2. **`run()` (Vòng lặp của Dispatcher Thread — đúng chuẩn Fig. 3-3)**:
   - Luồng Dispatcher chỉ làm nhiệm vụ rất nhẹ: gọi `listener.accept()`, lưu socket vào tập `clients` (`ConcurrentHashMap.newKeySet()`), đặt `SO_TIMEOUT = 5s` rồi gọi `workers.execute(...)` giao cho Worker Pool chạy `new PeerConnectionWorker(...).run()`.
   - Trong khối `finally` của worker luôn đóng socket và gỡ khỏi `clients`, chống rò rỉ file descriptor.
3. **`close()` (Tắt Server an toàn - Graceful Shutdown)**:
   - Đặt `running = false`, đóng `listener` để đánh thức luồng Dispatcher đang chặn ở `accept()`, `join` chờ Dispatcher kết thúc, đóng toàn bộ các socket khách đang mở trong `clients`, và gọi `workers.shutdownNow()` + `awaitTermination(5s)`.

---

### 4.2. Luồng Xử lý Yêu cầu Tải Chunk (`PeerConnectionWorker.java`)

Mỗi `PeerConnectionWorker` xử lý trọn vẹn vòng đời một phiên kết nối TCP từ Peer khác:
1. **Bước 1 — Kiểm tra Handshake bắt buộc**:
   - Đọc khung tin đầu tiên qua `WireCodec.readRequest(in)`. Nếu gói đầu tiên không phải là `WireCodec.Handshake` hợp lệ, trả ngay mã lỗi `ERROR (0x13)` và ngắt kết nối.
   - Gọi `policy.registerPeer(handshake.peerId())` để đưa Peer này vào danh sách xét duyệt của `TitForTatManager` (nhờ vậy một Peer mới tinh chưa có chunk nào vẫn có cơ hội nhận được slot *Optimistic Unchoke*!).
2. **Bước 2 — Vòng lặp phục vụ nhiều `ChunkRequest` trên cùng 1 kết nối TCP (Persistent Connection)**:
   - Đọc liên tiếp các request cho đến khi client đóng kết nối (`EOFException`):
     - Nếu nhận `UploadReport`: Cập nhật lượng byte đối tác báo đã gửi cho mình vào `policy.recordReportedContribution(...)`.
     - Nếu nhận `ChunkRequest(fileId, chunkIndex, bytesUploadedToYou)`:
       1. Kiểm tra `fileId` trong request không được mâu thuẫn với `fileId` đã khai báo lúc Handshake.
       2. Ghi nhận đóng góp vào `TitForTatManager`.
       3. Tra cứu file trong `ChunkStore`: nếu chưa có file (`file == null`), hoặc người dùng đã bấm *Stop seeding* (`!file.shareable()`), hoặc `chunkIndex` nằm ngoài phạm vi, hoặc bản thân Peer này chưa tải xong chunk đó (`!file.hasChunk(chunkIndex)`) $\rightarrow$ trả mã **`REJECT / CHUNK_NOT_FOUND (0x12)`** (vẫn giữ kết nối mở để client hỏi chunk khác).
       4. **Kiểm tra chính sách Tit-for-Tat**: Gọi `policy.mayUpload(handshake.peerId(), file.complete())`. Nếu bị từ chối $\rightarrow$ trả mã **`CHOKED (0x11)`**.
       5. **Đọc đĩa & Truyền chunk**: Gọi `byte[] bytes = file.readChunk(chunkIndex)`, đi qua `uploadLimiter` (nếu đang bật chế độ Benchmark), đóng gói khung **`OK_DATA (0x10)`** qua `WireCodec.writeResponse(...)`, `out.flush()`, cập nhật thống kê `policy.recordUpload(...)` và bắn sự kiện `UPLOAD` lên Node Console (`Sent chunk #... -> peer`).

---

### 4.3. Thuật toán Tit-for-Tat (`TitForTatManager.java`)

Cài đặt chính xác cơ chế của BitTorrent trong **Kurose & Ross — Fig. 2-14**:

1. **`recordContribution(String peerId, long bytes)` & `recordReportedContribution(...)`**:
   - Ghi nhận số byte hợp lệ nhận được từ `peerId` kèm mốc thời gian `Sample(clock.instant(), bytes)` vào hàng đợi hai đầu `Deque<Sample>`. Kết hợp đối chiếu giữa số byte tự đếm khi tải và số byte đối tác báo cáo (`Math.max`) để không tính trùng nhưng cũng không bỏ sót đóng góp hai chiều.
2. **`contribution(String peerId)` (Cửa sổ trượt 10 giây - Rolling 10s Window)**:
   - Tính mốc cắt `cutoff = clock.instant().minusSeconds(10)`.
   - Loại bỏ toàn bộ các mẫu cũ hơn 10 giây ở đầu hàng đợi (`samples.removeFirst()`), rồi tính tổng lượng byte Peer đó đã upload cho mình trong **10 giây gần nhất**.
3. **`recalculate()` (Chạy định kỳ mỗi 10 giây qua `@Scheduled` trong `PeerRuntime`)**:
   - **Chọn Top-4 Regular Unchoke**: Xếp hạng tất cả các Peer đã biết theo điểm `contribution(peer)` giảm dần, lấy **4 Peer đứng đầu** đưa vào tập `unchoked`.
   - **Chọn 1 Optimistic Unchoke (mỗi 30 giây)**: Nếu chưa có `optimistic`, hoặc `optimistic` vừa lọt vào Top-4, hoặc đã trôi qua $\ge 30$ giây kể từ lần xoay vòng trước (`Duration.between(lastRotation, now).getSeconds() >= 30`), chọn **ngẫu nhiên 1 Peer** trong nhóm còn lại (ngoài Top-4) làm `optimistic` mới.
4. **`mayUpload(String peerId, boolean completeSeeder)`**:
   - Cho phép upload nếu:
     - `unchoked.contains(peerId)` (thuộc Top-4 đối tác đóng góp tốt nhất), HOẶC
     - `Objects.equals(optimistic, peerId)` (đang giữ vé Optimistic Unchoke), HOẶC
     - `completeSeeder == true`: Khi bản thân node đã tải xong 100% file (trở thành **Pure Seeder**, không còn nhu cầu tải thêm từ ai nữa), node mở upload công bằng cho các Leecher trong mạng để tối đa hóa tốc độ phân phối của toàn Swarm.

---

### 4.4. Quản lý Khối Dữ liệu Đĩa Cục bộ (`ChunkStore.java`)

Mỗi file trên đĩa của một Peer được cô lập gọn trong thư mục `peer-storage/<peerId>/<fileId>/` gồm:
- `content.bin`: Nội dung nhị phân của file (được cấp phát trước đúng kích thước `fileSize`).
- `metadata.torrent.json`: Bản sao metadata để tự khôi phục khi tắt/bật lại Peer.
- `bitfield.bin`: Mảng bit (`java.util.BitSet`) đánh dấu những chunk nào đã tải và xác minh SHA-256 thành công.
- `published`: File đánh dấu trạng thái đang cho phép chia sẻ (`shareable = true`).

#### Các phương thức quan trọng trong `ChunkStore` & `StoredFile`:
- **`ChunkStore(Path root)` & `restore(...)` (Cơ chế tự phục hồi sau sự cố)**: Khi khởi động lại Peer, `ChunkStore` quét thư mục đĩa, đọc lại `bitfield.bin` và **băm kiểm tra lại SHA-256 của từng chunk trên đĩa**; nếu chunk nào bị hỏng trên đĩa thì tự động xóa bit đó để tải lại, không bao giờ phát tán dữ liệu lỗi cho Peer khác!
- **`writeVerified(int index, byte[] bytes)`**: Kiểm tra lại độ dài + mã SHA-256, ghi trực tiếp vào đúng vị trí `offset = (long) index * chunkSize` qua `FileChannel.write(buffer, offset)`, ép ghi xuống đĩa vật lý (`channel.force(true)`), và lưu `bitfield.bin` theo cơ chế ghi file tạm rồi đổi tên nguyên tử (`ATOMIC_MOVE`).
- **`readChunk(int index)`**: Kiểm tra `hasChunk(index)` (chỉ cho phép đọc chunk đã verified!), dùng `RandomAccessFile` nhảy (`seek`) thẳng tới byte `index * chunkSize` và đọc đúng `chunkLength(index)` byte để trả cho `PeerConnectionWorker`.
- **`stopSharing()` & `announce()`**: Bật/tắt cờ `shareable` và xóa/tạo file `published` (phục vụ chức năng *Stop seeding* / *Resume seeding* mà vẫn giữ nguyên file trên đĩa).
- **`evict(String fileId)`**: Đóng `FileChannel` và xóa toàn bộ cây thư mục con của riêng `fileId` đó (phục vụ chức năng *Delete local*).

---

## 5. Giao thức Nhị phân TCP (`WireCodec`) & Kiểm thử Tự động

Khung truyền TCP giữa Peer-to-Peer sử dụng định dạng nhị phân Big-Endian gọn nhẹ và có kiểm soát kích thước tối đa (`DEFAULT_MAX_FRAME_BYTES`):
- **Header chung**: `[4 bytes: frameLength] [1 byte: VERSION = 1] [1 byte: type/status]`
- **Các loại Request**:
  - `HANDSHAKE (0x01)`: `peerId` + `username` + `listenPort (int)` + `fileId`
  - `REQUEST_CHUNK (0x02)`: `fileId` + `chunkIndex (int)` + `bytesUploadedToYou (long)`
  - `REPORT_UPLOAD_BYTES (0x03)`: `bytesUploadedToYou (long)`
- **Các loại Response**:
  - `OK_DATA (0x10)`: `chunkIndex (int)` + `dataLength (int)` + `byte[] payload`
  - `CHOKED (0x11)`, `REJECT / CHUNK_NOT_FOUND (0x12)`, `ERROR (0x13)`: Khung trạng thái 2 byte, không kèm payload.

### Kiểm thử chứng minh (`PeerServerTest.java` & `ChunkStoreRecoveryTest.java`)
- Chạy lệnh: `mvn -pl peer-node -Dtest=PeerServerTest,ChunkStoreRecoveryTest test`
- Kiểm chứng đầy đủ: phục vụ nhiều client song song trên Worker Pool, từ chối Peer bị `CHOKED` ngoài Top-4, xoay vòng `Optimistic Unchoke` sau 30 giây, và khôi phục dữ liệu an toàn từ đĩa khi khởi động lại.

---

## 6. Câu hỏi Vấn đáp Thường gặp cho Student 2

1. **Hỏi: Tại sao dùng mô hình Dispatcher/Worker (Fig. 3-3) với ThreadPool cố định 16 luồng mà không tạo `new Thread()` mới cho mỗi kết nối đến?**
   - **Trả lời**: Nếu tạo 1 luồng mới cho mỗi kết nối (Thread-per-connection không giới hạn), khi có hàng trăm Peer cùng xin chunk sẽ gây tốn RAM cho stack của luồng, tăng chi phí chuyển ngữ cảnh CPU (context switching) và nghẽn I/O ổ cứng. Với Dispatcher/Worker (`MAX_WORKERS = 16`, `MAX_QUEUE = 128`), Dispatcher nhận kết nối tức thì, còn 16 Worker giới hạn mức độ đọc đĩa song song ở ngưỡng tối ưu và chống quá tải bộ nhớ.

2. **Hỏi: Tại sao trong thuật toán Tit-for-Tat (Fig. 2-14), ngoài Top-4 Peer tốt nhất lại bắt buộc phải có thêm 1 slot Optimistic Unchoke mỗi 30 giây?**
   - **Trả lời**: Nếu chỉ có Top-4, một **Peer mới tinh vừa tham gia mạng (chưa có chunk nào trong tay)** sẽ không có gì để upload cho ai $\rightarrow$ điểm đóng góp bằng `0` $\rightarrow$ bị tất cả mọi người `CHOKED` vĩnh viễn (Deadlock khởi đầu). Nhờ 1 slot *Optimistic Unchoke* chọn ngẫu nhiên mỗi 30 giây, Peer mới nhận được các chunk đầu tiên miễn phí, từ đó bắt đầu có dữ liệu để trao đổi ngược lại và leo lên Top-4.

3. **Hỏi: Một Peer đang tải dở file (mới có 3/10 chunks) thì có thể làm Uploader phục vụ 3 chunks đó cho Peer khác ngay không? Làm sao đảm bảo không gửi nhầm vùng byte chưa tải xong?**
   - **Trả lời**: Có! Đó chính là bản chất **Servent** của P2P. `ChunkStore` chỉ bật bit trong `BitSet available` **sau khi** chunk đó đã kiểm tra khớp mã băm `SHA-256` và ghi `channel.force(true)` xuống đĩa. Khi Peer khác hỏi xin chunk, `PeerConnectionWorker` kiểm tra `file.hasChunk(chunkIndex)`: với chunk `0..2` đã có bit thì đọc gửi ngay, còn chunk `3..9` chưa có bit sẽ trả `REJECT (0x12)`.
