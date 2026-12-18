import Darwin
import Foundation

enum PtcPairFiles {
    // Apple permits cancel() from any thread. The lock orders request registration
    // with cancellation, while only the coordinated accessor ever owns a descriptor.
    private final class CoordinationLease:@unchecked Sendable {
        let coordinator=NSFileCoordinator(filePresenter:nil)
        private let lock=NSLock()
        private var cancelled=false

        func check()throws {
            lock.lock()
            defer {lock.unlock()}
            if cancelled {throw CancellationError()}
        }

        func register(_ start:()->Void)throws {
            lock.lock()
            defer {lock.unlock()}
            guard !cancelled else {throw CancellationError()}
            start()
        }

        func cancel() {
            lock.lock()
            cancelled=true
            lock.unlock()
            coordinator.cancel()
        }
    }

    private static let filesQueue:OperationQueue = {
        let queue=OperationQueue()
        queue.name="org.silverlab.ptc.files"
        queue.qualityOfService = .userInitiated
        return queue
    }()

    static func evaluate(ownedA:Data,selectedB:URL,
                         checkActive:@escaping @Sendable () throws -> Void = {})async throws->PtcPairStats.Report {
        try await run(ownedA:ownedA,selectedB:selectedB,queue:filesQueue,registered:{},checkActive:checkActive)
    }

    private static func run(ownedA:Data,selectedB:URL,queue:OperationQueue,
                            registered:@escaping @Sendable ()->Void,
                            checkActive:@escaping @Sendable () throws -> Void)async throws->PtcPairStats.Report {
        let lease=CoordinationLease()
        let worker=Task.detached(priority:.userInitiated) {
            try Task.checkCancellation()
            try lease.check()
            guard selectedB.isFileURL else {throw PtcRefusal.unreadable}
            // Local files already accessible in the sandbox need not return a scope.
            let scoped=selectedB.startAccessingSecurityScopedResource()
            defer {if scoped {selectedB.stopAccessingSecurityScopedResource()}}
            let intent=NSFileAccessIntent.readingIntent(with:selectedB,options:[.withoutChanges])
            let answer:PtcPairStats.Report=try await withCheckedThrowingContinuation { continuation in
                do {
                    try lease.register {
                        lease.coordinator.coordinate(with:[intent],queue:queue) { error in
                            continuation.resume(with:Result {
                                try lease.check()
                                guard error==nil else {throw PtcRefusal.unreadable}
                                return try readDescriptor(ownedA:ownedA,url:intent.url) {
                                    try lease.check()
                                    try checkActive()
                                }
                            })
                        }
                    }
                    registered()
                } catch {continuation.resume(throwing:error)}
            }
            try Task.checkCancellation()
            return answer
        }
        let answer=try await withTaskCancellationHandler(operation:{try await worker.value},onCancel:{
            worker.cancel()
            lease.cancel()
        })
        try Task.checkCancellation()
        return answer
    }

    #if DEBUG
    // Local QA only: a real NSFileCoordinator request is registered while its
    // accessor queue is suspended; cancellation must not reach positional reads.
    static func cancelBeforeAccessorControl(ownedA:Data,selectedB:URL)async throws {
        let queue=OperationQueue()
        queue.isSuspended=true
        var handle:Task<PtcPairStats.Report,Error>?
        await withCheckedContinuation { (registered:CheckedContinuation<Void,Never>) in
            handle=Task {
                try await run(ownedA:ownedA,selectedB:selectedB,queue:queue,
                              registered:{registered.resume()},checkActive:{throw PtcRefusal.storage})
            }
        }
        guard let handle else {throw PtcRefusal.storage}
        handle.cancel()
        queue.isSuspended=false
        do {_=try await handle.value;throw PtcRefusal.storage}
        catch is CancellationError {}
    }
    #endif

    private static func readDescriptor(ownedA:Data,url:URL,check:@escaping () throws -> Void)throws->PtcPairStats.Report {
        guard url.isFileURL else {throw PtcRefusal.unreadable}
        let fd=url.withUnsafeFileSystemRepresentation { path -> Int32 in
            guard let path else {return -1}
            return Darwin.open(path,O_RDONLY|O_CLOEXEC|O_NONBLOCK)
        }
        guard fd>=0 else {throw PtcRefusal.unreadable}
        defer {_=Darwin.close(fd)}
        var before=stat()
        guard Darwin.fstat(fd,&before)==0,(before.st_mode & mode_t(S_IFMT))==mode_t(S_IFREG),
              before.st_size>=0 else {throw PtcRefusal.unreadable}
        guard (16...off_t(PtcDngReader.maximumBytes)).contains(before.st_size) else {throw PtcRefusal.storage}
        let count=Int(before.st_size)
        let source=PtcReadAt(size:count) { start,out in
            guard let base=out.baseAddress else {throw PtcRefusal.storage}
            var used=0
            while used<out.count {
                try check()
                let n=Darwin.pread(fd,base.advanced(by:used),out.count-used,off_t(start+used))
                if n<0 {
                    if errno==EINTR {continue}
                    throw PtcRefusal.unreadable
                }
                guard n>0 else {throw PtcRefusal.storage}
                used+=n
            }
        }
        let pair=Result {try PtcPairStats.evaluate(ownedA,source,check:check)}
        try check()
        var after=stat()
        guard Darwin.fstat(fd,&after)==0,before.st_dev==after.st_dev,before.st_ino==after.st_ino,
              before.st_size==after.st_size,sameTime(before.st_mtimespec,after.st_mtimespec),
              sameTime(before.st_ctimespec,after.st_ctimespec) else {throw PtcRefusal.unreadable}
        return try pair.get()
    }

    private static func sameTime(_ a:timespec,_ b:timespec)->Bool {a.tv_sec==b.tv_sec && a.tv_nsec==b.tv_nsec}
}
