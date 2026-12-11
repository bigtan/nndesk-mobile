// @author kongweiguang
import Foundation

/// 设备记录和端点必须同时匹配。替换记录、切换设备时均不继承另一目标的凭据。
public struct DeviceCredentialKey: Hashable, Sendable {
    let deviceId: String
    let endpoint: String

    /// 端点大小写不影响节点身份，设备簿 ID 则保持原样。
    public init(_ device: DeviceItem) {
        deviceId = device.deviceId
        endpoint = device.endpointId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }
}

/// 只驻留当前主控台内存。nil 表示需要人工输入，空字符串表示使用会话或同账号授权。
public struct DeviceAuthorization: Sendable {
    private var credentials: [DeviceCredentialKey: String] = [:]

    /// 空缓存不会将未信任主机视为已授权。
    public init() {}

    /// 信任与本机会话优先于密码，这两条路径都不应向后端发送多余凭据。
    public func credential(for device: DeviceItem, activeSession: Bool) -> String? {
        if device.sameAccountTrusted || activeSession { return "" }
        return credentials[DeviceCredentialKey(device)]
    }

    /// 空白输入同时撤销旧缓存，保留密码内部空白与连字符。
    public mutating func remember(_ value: String, for device: DeviceItem) {
        let cleaned = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let key = DeviceCredentialKey(device)
        guard !key.endpoint.isEmpty && !key.deviceId.isEmpty else { return }
        credentials[key] = cleaned.isEmpty ? nil : cleaned
    }
}
