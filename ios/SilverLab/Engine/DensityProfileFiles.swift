import Darwin
import Foundation

/// One coordinated read request for two transient reference files; never
/// build an owned file/decoded plane for references or persist their URLs.
enum DensityProfileFiles {
    private final class Lease: @unchecked Sendable {
        let coordinator = NSFileCoordinator(filePresenter: nil)
        private let lock = NSLock()
        private var cancelled = false

        func check() throws {
            lock.lock()
            defer { lock.unlock() }
            if cancelled { throw CancellationError() }
        }

        func register(_ action: () -> Void) throws {
            lock.lock()
            defer { lock.unlock() }
            if cancelled { throw CancellationError() }
            action()
        }

        func cancel() {
            lock.lock()
            cancelled = true
            lock.unlock()
            // Apple supports this from any thread. The accessor alone owns
            // both descriptors; never close a descriptor out from under pread.
            coordinator.cancel()
        }
    }

    private static let filesQueue: OperationQueue = {
        let queue = OperationQueue()
        queue.name = "org.silverlab.density.files"
        queue.qualityOfService = .userInitiated
        return queue
    }()

    static func evaluate(negative: Data, open: URL, dark: URL,
                         captureID: UUID? = nil, proof: VerifiedRawDensityPatch? = nil,
                         checkActive: @escaping @Sendable () throws -> Void = {}) async throws -> DngDensityProfile.Report {
        try await run(negative:negative,open:open,dark:dark,queue:filesQueue,
                      checkActive:checkActive,registered:{},observedRead:nil,captureID:captureID,proof:proof)
    }

    private static func run(
        negative: Data, open: URL, dark: URL, queue: OperationQueue,
        checkActive: @escaping @Sendable () throws -> Void,
        registered: @escaping @Sendable () -> Void,
        observedRead: (@Sendable (Int) -> Void)?,
        captureID: UUID? = nil, proof: VerifiedRawDensityPatch? = nil
    ) async throws -> DngDensityProfile.Report {
        let lease = Lease()
        let worker = Task.detached(priority:.userInitiated) {
            try Task.checkCancellation()
            try lease.check()
            guard open.isFileURL, dark.isFileURL else { throw PtcRefusal.unreadable }
            guard open != dark, open.standardizedFileURL != dark.standardizedFileURL
            else { throw DngDensityProfile.Refusal(.duplicate) }
            let openScoped = open.startAccessingSecurityScopedResource()
            let darkScoped = dark.startAccessingSecurityScopedResource()
            defer {
                if darkScoped { dark.stopAccessingSecurityScopedResource() }
                if openScoped { open.stopAccessingSecurityScopedResource() }
            }
            let o = NSFileAccessIntent.readingIntent(with:open,options:[.withoutChanges])
            let b = NSFileAccessIntent.readingIntent(with:dark,options:[.withoutChanges])
            do {
                let report: DngDensityProfile.Report = try await withCheckedThrowingContinuation { continuation in
                    do {
                        try lease.register {
                            // One coordinated call for both inputs, not nested
                            // coordinators which could deadlock other presenters.
                            lease.coordinator.coordinate(with:[o,b],queue:queue) { error in
                                continuation.resume(with:Result {
                                    try lease.check()
                                    guard error == nil else { throw PtcRefusal.unreadable }
                                    return try readReferences(negative:negative,open:o.url,dark:b.url,
                                        check:{ try lease.check(); try checkActive() },observedRead:observedRead,
                                        captureID:captureID,proof:proof)
                                })
                            }
                        }
                        registered()
                    } catch { continuation.resume(throwing:error) }
                }
                try Task.checkCancellation()
                return report
            } catch is CancellationError {
                try Task.checkCancellation()
                try lease.check()
                // An abort while the request itself is still active must
                // terminate as unreadable instead of leaving a busy view.
                throw PtcRefusal.unreadable
            }
        }
        let result = try await withTaskCancellationHandler(operation:{ try await worker.value },onCancel:{
            worker.cancel()
            lease.cancel()
        })
        try Task.checkCancellation()
        return result
    }

    private static func readReferences(
        negative: Data, open: URL, dark: URL,
        check: @escaping () throws -> Void, observedRead: (@Sendable (Int) -> Void)?,
        captureID: UUID?, proof: VerifiedRawDensityPatch?
    ) throws -> DngDensityProfile.Report {
        try check()
        let a = try Reference(open)
        defer { a.close() }
        try check()
        let b = try Reference(dark)
        defer { b.close() }
        guard a.before.st_dev != b.before.st_dev || a.before.st_ino != b.before.st_ino
        else { throw DngDensityProfile.Refusal(.duplicate) }
        let outcome = Result {
            try DngDensityProfile.evaluate(negative,open:a.reader(check:check,observedRead:observedRead),
                                           dark:b.reader(check:check,observedRead:observedRead),
                                           captureID:captureID,proof:proof,check:check)
        }
        try check()
        try a.verifyUnchanged()
        try b.verifyUnchanged()
        return try outcome.get()
    }

    /// Stays entirely in one coordinated accessor. No file handle is captured
    /// by an asynchronous SwiftUI task or closed by a second thread.
    private struct Reference {
        let fd: Int32
        let before: stat

        init(_ url: URL) throws {
            guard url.isFileURL else { throw PtcRefusal.unreadable }
            let fd = url.withUnsafeFileSystemRepresentation { path -> Int32 in
                guard let path else { return -1 }
                return Darwin.open(path,O_RDONLY | O_CLOEXEC | O_NONBLOCK)
            }
            guard fd >= 0 else { throw PtcRefusal.unreadable }
            do {
                var before = stat()
                guard Darwin.fstat(fd,&before) == 0,
                      (before.st_mode & mode_t(S_IFMT)) == mode_t(S_IFREG),
                      before.st_size >= 0 else { throw PtcRefusal.unreadable }
                guard (16...off_t(PtcDngReader.maximumBytes)).contains(before.st_size)
                else { throw PtcRefusal.storage }
                self.fd = fd
                self.before = before
            } catch {
                _ = Darwin.close(fd)
                throw error
            }
        }

        func close() { _ = Darwin.close(fd) }

        func verifyUnchanged() throws {
            var after = stat()
            guard Darwin.fstat(fd,&after) == 0, before.st_dev == after.st_dev, before.st_ino == after.st_ino,
                  before.st_size == after.st_size, sameTime(before.st_mtimespec,after.st_mtimespec),
                  sameTime(before.st_ctimespec,after.st_ctimespec)
            else { throw PtcRefusal.unreadable }
        }

        func reader(check: @escaping () throws -> Void, observedRead: (@Sendable (Int) -> Void)?) -> PtcReadAt {
            PtcReadAt(size:Int(before.st_size)) { start,out in
                guard let base = out.baseAddress else { throw PtcRefusal.storage }
                var used = 0
                while used < out.count {
                    try check()
                    let n = Darwin.pread(fd,base.advanced(by:used),out.count-used,off_t(start+used))
                    if n < 0 {
                        if errno == EINTR { continue }
                        throw PtcRefusal.unreadable
                    }
                    guard n > 0 else { throw PtcRefusal.storage }
                    used += n
                }
                observedRead?(out.count)
            }
        }

        private func sameTime(_ a: timespec, _ b: timespec) -> Bool {
            a.tv_sec == b.tv_sec && a.tv_nsec == b.tv_nsec
        }
    }

    #if DEBUG
    static func cancelBeforeAccessorControl(negative: Data, open: URL, dark: URL) async throws {
        let queue = OperationQueue()
        queue.isSuspended = true
        var handle: Task<DngDensityProfile.Report,Error>?
        await withCheckedContinuation { (registered: CheckedContinuation<Void,Never>) in
            handle = Task {
                try await run(negative:negative,open:open,dark:dark,queue:queue,
                              checkActive:{throw PtcRefusal.storage},registered:{registered.resume()},observedRead:nil)
            }
        }
        guard let handle else { throw PtcRefusal.storage }
        handle.cancel()
        queue.isSuspended = false
        do { _ = try await handle.value; throw PtcRefusal.storage }
        catch is CancellationError { }
    }

    static func cancelDuringReadControl(negative: Data, open: URL, dark: URL, rasterReadSize: Int = 254) async throws {
        let readStarted = DispatchSemaphore(value:0), release = DispatchSemaphore(value:0)
        let operation = Task {
            try await run(negative:negative,open:open,dark:dark,queue:filesQueue,
                          checkActive:{},registered:{},observedRead:{ count in
                guard count == rasterReadSize else { return }
                readStarted.signal()
                _ = release.wait(timeout:.now()+5)
            })
        }
        let started: Bool = await withCheckedContinuation { continuation in
            DispatchQueue.global().async {
                continuation.resume(returning:readStarted.wait(timeout:.now()+5) == .success)
            }
        }
        operation.cancel()
        release.signal()
        guard started else { throw PtcRefusal.storage }
        do { _ = try await operation.value; throw PtcRefusal.storage }
        catch is CancellationError { }
    }
    #endif
}
