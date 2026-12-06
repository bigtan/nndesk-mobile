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

            Task { @MainActor [weak self] in
                guard let self, self.isCanvasFirstResponderDesired else { return }
                if pressed {
                    self.onExternalKeyboardDetected?()
                }
                self.store?.sendHardwareHidKey(hidUsage: rawHid, pressed: pressed, modifiersMask: modMask)
            }
        }
    }
    #endif
}
#endif
