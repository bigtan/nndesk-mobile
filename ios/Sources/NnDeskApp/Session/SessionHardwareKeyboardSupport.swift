// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import Foundation
import UIKit
#if canImport(GameController)
import GameController
#endif

/// `UITextInput` 虚拟文档游标位置对象（以 UTF-16 偏移量度量前导哨兵字符 + 拼音组词缓冲，供会话与终端输入桥共享）。
public final class SessionTextPosition: UITextPosition {
    public let offset: Int

    public init(offset: Int) {
        self.offset = max(0, offset)
        super.init()
    }
}

/// `UITextInput` 虚拟文档区间对象（供 `SessionKeyInputControl` 与 `TerminalKeyInputControl` 共享）。
public final class SessionTextRange: UITextRange {
    public let startOffset: Int
    public let endOffset: Int

    public init(startOffset: Int, endOffset: Int) {
        let lo = max(0, min(startOffset, endOffset))
        let hi = max(lo, max(startOffset, endOffset))
        self.startOffset = lo
        self.endOffset = hi
        super.init()
    }

    public override var start: UITextPosition {
        SessionTextPosition(offset: startOffset)
    }

    public override var end: UITextPosition {
        SessionTextPosition(offset: endOffset)
    }

    public override var isEmpty: Bool {
        startOffset == endOffset
    }
}

// MARK: - SessionKeyInputControl 系统输入法模式下外接物理键盘按需分流扩展

extension SessionKeyInputControl {
    /// `systemIme` 模式下处理外接物理键盘按下：
    /// - 拼音组词进行中时全量交由 `super.pressesBegan` 驱动候选词翻页与数字选词；
    /// - 空组词缓冲时，仅拦截控制/导航/功能键及带 `Ctrl/Alt/Cmd` 修饰的快捷键直发 HID，
    ///   普通无修饰可打印键放行给 `super.pressesBegan` 触发系统中文拼音 `setMarkedText`，杜绝首字母被吞。
    public override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        if let markedBuffer, !markedBuffer.isEmpty {
            super.pressesBegan(presses, with: event)
            return
        }

        var unhandled: Set<UIPress> = []
        for press in presses {
            guard let key = press.key else {
                unhandled.insert(press)
                continue
            }
            let rawHid = Int32(key.keyCode.rawValue)
            guard (0x04...0xE7).contains(rawHid), Self.shouldInterceptHardwareKeyInSystemIme(key: key, rawHid: rawHid) else {
                unhandled.insert(press)
                continue
            }
            pressedHardwareUsages.insert(rawHid)
            if !key.characters.isEmpty {
                lastHardwareEchoText = key.characters
                lastHardwareEchoTimestamp = ProcessInfo.processInfo.systemUptime
            }
            let modMask = Self.modifierBitmask(from: key.modifierFlags)
            onHardwareHidKey?(rawHid, true, modMask)
        }
        if !unhandled.isEmpty {
            super.pressesBegan(unhandled, with: event)
        }
    }

    public override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        var unhandled: Set<UIPress> = []
        for press in presses {
            guard let key = press.key else {
                unhandled.insert(press)
                continue
            }
            let rawHid = Int32(key.keyCode.rawValue)
            if pressedHardwareUsages.remove(rawHid) != nil {
                let modMask = Self.modifierBitmask(from: key.modifierFlags)
                onHardwareHidKey?(rawHid, false, modMask)
            } else {
                unhandled.insert(press)
            }
        }
        if !unhandled.isEmpty {
            super.pressesEnded(unhandled, with: event)
        }
    }

    public override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        releaseTrackedHardwareKeys()
        super.pressesCancelled(presses, with: event)
    }

    /// 判定在 `systemIme` 模式下该物理按键是否应绕过系统输入法直接作为 USB HID 发送。
    public static func shouldInterceptHardwareKeyInSystemIme(key: UIKey, rawHid: Int32) -> Bool {
        let flags = key.modifierFlags
        if flags.contains(.control) || flags.contains(.alternate) || flags.contains(.command) {
            return true
        }
        if (0x3A...0x45).contains(rawHid) || (0x68...0x73).contains(rawHid) {
            return true
        }
        switch key.keyCode {
        case .keyboardEscape,
             .keyboardTab,
             .keyboardReturnOrEnter,
             .keypadEnter,
             .keyboardDeleteOrBackspace,
             .keyboardDeleteForward,
             .keyboardInsert,
             .keyboardUpArrow,
             .keyboardDownArrow,
             .keyboardLeftArrow,
             .keyboardRightArrow,
             .keyboardHome,
             .keyboardEnd,
             .keyboardPageUp,
             .keyboardPageDown:
            return true
        default:
            return false
        }
    }
}

// MARK: - TouchGestureHostUIView 外接物理键盘（GCKeyboard + UIPresses）直通扩展

extension TouchGestureHostUIView {
    public override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        #if canImport(GameController)
        if GCKeyboard.coalesced != nil {
            // 已由 GCKeyboard 硬件通道接管时避免与 UIKit 响应链重复派发
            return
        }
        #endif
        var unhandled: Set<UIPress> = []
        for press in presses {
            guard let key = press.key else {
                unhandled.insert(press)
                continue
            }
            let hid = Int32(key.keyCode.rawValue)
            guard (0x04...0xE7).contains(hid) else {
                unhandled.insert(press)
                continue
            }
            onExternalKeyboardDetected?()
            pressedResponderHidUsages.insert(hid)
            let mask = SessionKeyInputControl.modifierBitmask(from: key.modifierFlags)
            store?.sendHardwareHidKey(
                hidUsage: hid,
                pressed: true,
                modifiersMask: mask,
                equivalentChar: key.characters.first
            )
        }
        if !unhandled.isEmpty {
            super.pressesBegan(unhandled, with: event)
        }
    }

    public override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        #if canImport(GameController)
        if GCKeyboard.coalesced != nil {
            return
        }
        #endif
        for press in presses {
            if let key = press.key {
                let hid = Int32(key.keyCode.rawValue)
                if pressedResponderHidUsages.remove(hid) != nil {
                    let mask = SessionKeyInputControl.modifierBitmask(from: key.modifierFlags)
                    store?.sendHardwareHidKey(hidUsage: hid, pressed: false, modifiersMask: mask)
                }
            }
        }
    }

    public override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        releaseResponderHardwareKeys()
        super.pressesCancelled(presses, with: event)
    }

    func releaseResponderHardwareKeys() {
        let pending = pressedResponderHidUsages
        pressedResponderHidUsages.removeAll()
        for hid in pending {
            store?.sendHardwareHidKey(hidUsage: hid, pressed: false, modifiersMask: 0)
        }
    }

    func setupGameControllerKeyboardObserver() {
        #if canImport(GameController)
        attachCoalescedGCKeyboardIfAvailable()
        gcConnectObserver = NotificationCenter.default.addObserver(
            forName: .GCKeyboardDidConnect,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.attachCoalescedGCKeyboardIfAvailable()
            }
        }
        #endif
    }

    #if canImport(GameController)
    func attachCoalescedGCKeyboardIfAvailable() {
        guard let input = GCKeyboard.coalesced?.keyboardInput else { return }
        boundGCKeyboard = input
        input.keyChangedHandler = { [weak self] keyboard, _, keyCode, pressed in
            let rawHid = Int32(keyCode.rawValue)
            guard (0x04...0xE7).contains(rawHid) else { return }
            var modMask: Int32 = 0
            if keyboard.button(forKeyCode: .leftShift)?.isPressed == true
                || keyboard.button(forKeyCode: .rightShift)?.isPressed == true { modMask |= 1 << 0 }
            if keyboard.button(forKeyCode: .leftControl)?.isPressed == true
                || keyboard.button(forKeyCode: .rightControl)?.isPressed == true { modMask |= 1 << 1 }
            if keyboard.button(forKeyCode: .leftAlt)?.isPressed == true
                || keyboard.button(forKeyCode: .rightAlt)?.isPressed == true { modMask |= 1 << 2 }
            if keyboard.button(forKeyCode: .leftGUI)?.isPressed == true
                || keyboard.button(forKeyCode: .rightGUI)?.isPressed == true { modMask |= 1 << 3 }

            let resolvedModMask = modMask
            Task { @MainActor [weak self] in
                guard let self else { return }
                if pressed && !self.isCanvasFirstResponderDesired {
                    return
                }
                if pressed {
                    self.onExternalKeyboardDetected?()
                }
                self.store?.sendHardwareHidKey(hidUsage: rawHid, pressed: pressed, modifiersMask: resolvedModMask)
            }
        }
    }
    #endif
}
#endif
