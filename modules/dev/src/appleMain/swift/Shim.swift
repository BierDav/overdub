import Foundation

// Kotlin cannot call Swift, so this offers a few functions of C. It is compiled together with
// IrohLib.swift from iroh. `Iroh.kt` next to it is the other side.

public typealias Pointer = UnsafeMutableRawPointer
public typealias Done = @convention(c) (Pointer?, Pointer?, UnsafePointer<UInt8>?, Int, UnsafePointer<CChar>?) -> Void

private struct Caller: @unchecked Sendable {
    let context: Pointer?
    let done: Done

    func answers(_ work: @escaping @Sendable () async throws -> (AnyObject?, Data)) {
        Task.detached {
            do {
                let (object, bytes) = try await work()
                let kept = object.map { Unmanaged.passRetained($0).toOpaque() }
                bytes.withUnsafeBytes {
                    done(context, kept, $0.bindMemory(to: UInt8.self).baseAddress, $0.count, nil)
                }
            } catch {
                "\(error)".withCString { done(context, nil, nil, 0, $0) }
            }
        }
    }
}

private func object<T: AnyObject>(_ pointer: Pointer) -> T {
    Unmanaged<T>.fromOpaque(pointer).takeUnretainedValue()
}

@_cdecl("overdub_iroh_bind")
public func bind(_ context: Pointer?, _ done: @escaping Done) {
    Caller(context: context, done: done).answers {
        (try await Endpoint.bind(options: EndpointOptions()), Data())
    }
}

@_cdecl("overdub_iroh_connect")
public func connect(
    _ endpoint: Pointer, _ key: UnsafePointer<CChar>, _ address: UnsafePointer<CChar>,
    _ name: UnsafePointer<CChar>, _ context: Pointer?, _ done: @escaping Done
) {
    let endpoint: Endpoint = object(endpoint)
    let key = String(cString: key), address = String(cString: address), name = String(cString: name)
    Caller(context: context, done: done).answers {
        let id = try EndpointId.fromString(s: key)
        let computer = EndpointAddr(id: id, relayUrl: nil, addresses: [address])
        return (try await endpoint.connect(addr: computer, alpn: Data(name.utf8)), Data())
    }
}

@_cdecl("overdub_iroh_ask")
public func ask(
    _ connection: Pointer, _ question: UnsafePointer<UInt8>, _ size: Int, _ context: Pointer?,
    _ done: @escaping Done
) {
    let connection: Connection = object(connection)
    let question = Data(bytes: question, count: size)
    Caller(context: context, done: done).answers {
        let stream = try await connection.openBi()
        try await stream.send().writeAll(buf: question)
        try await stream.send().finish()
        return (stream.recv(), Data())
    }
}

@_cdecl("overdub_iroh_read")
public func read(_ stream: Pointer, _ context: Pointer?, _ done: @escaping Done) {
    let stream: RecvStream = object(stream)
    Caller(context: context, done: done).answers {
        (nil, try await stream.read(sizeLimit: 65_536))
    }
}

@_cdecl("overdub_iroh_close_connection")
public func closeConnection(_ connection: Pointer) {
    let connection: Connection = object(connection)
    try? connection.close(errorCode: 0, reason: Data())
}

@_cdecl("overdub_iroh_close_endpoint")
public func closeEndpoint(_ endpoint: Pointer) {
    let endpoint: Endpoint = object(endpoint)
    Task.detached { try? await endpoint.close() }
}

@_cdecl("overdub_iroh_release")
public func release(_ object: Pointer) {
    Unmanaged<AnyObject>.fromOpaque(object).release()
}
