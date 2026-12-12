using System.Runtime.InteropServices;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Input;

public readonly record struct InputSendResult(uint Sent, uint Expected, int LastWin32Error);

public interface IInputInjector
{
    InputSendResult SendMouse(short dx, short dy, short wheel, byte prevButtonsMask, byte newButtonsMask);
    InputSendResult SendUnicodeText(string text);
    InputSendResult SendVirtualKey(ushort virtualKeyCode, bool isKeyUp);
}

/// <summary>
/// Win32 <c>SendInput</c> wrapper for relative mouse motion/buttons/wheel, UTF-16 Unicode text
/// (including surrogate pairs for emoji), and Windows Virtual-Key events.
/// </summary>
public sealed class Win32InputInjector : IInputInjector
{
    internal const uint InputMouse = 0;
    internal const uint InputKeyboard = 1;

    internal const uint MouseEventfMove = 0x0001;
    internal const uint MouseEventfLeftDown = 0x0002;
    internal const uint MouseEventfLeftUp = 0x0004;
    internal const uint MouseEventfRightDown = 0x0008;
    internal const uint MouseEventfRightUp = 0x0010;
    internal const uint MouseEventfMiddleDown = 0x0020;
    internal const uint MouseEventfMiddleUp = 0x0040;
    internal const uint MouseEventfWheel = 0x0800;

    internal const uint KeyEventfExtendedKey = 0x0001;
    internal const uint KeyEventfKeyUp = 0x0002;
    internal const uint KeyEventfUnicode = 0x0004;

    private const ushort VkReturn = 0x0D;
    private const uint MapVkToVsc = 0;

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint nInputs, [In] INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll")]
    private static extern uint MapVirtualKeyW(uint uCode, uint uMapType);

    [StructLayout(LayoutKind.Sequential)]
    internal struct INPUT
    {
        public uint type;
        public InputUnion u;
    }

    [StructLayout(LayoutKind.Explicit)]
    internal struct InputUnion
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
        [FieldOffset(0)] public HARDWAREINPUT hi;
    }

    [StructLayout(LayoutKind.Sequential)]
    internal struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    internal struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    internal struct HARDWAREINPUT
    {
        public uint uMsg;
        public ushort wParamL;
        public ushort wParamH;
    }

    public InputSendResult SendMouse(short dx, short dy, short wheel, byte prevButtonsMask, byte newButtonsMask)
    {
        var inputs = BuildMouseInputs(dx, dy, wheel, prevButtonsMask, newButtonsMask);
        return Dispatch(inputs);
    }

    public InputSendResult SendUnicodeText(string text)
    {
        if (string.IsNullOrEmpty(text))
        {
            return new InputSendResult(0, 0, 0);
        }

        var inputs = BuildUnicodeTextInputs(text);
        return Dispatch(inputs);
    }

    public InputSendResult SendVirtualKey(ushort virtualKeyCode, bool isKeyUp)
    {
        ushort scan = (ushort)MapVirtualKeyW(virtualKeyCode, MapVkToVsc);
        var input = BuildVirtualKeyInput(virtualKeyCode, isKeyUp, scan);
        return Dispatch([input]);
    }

    private static InputSendResult Dispatch(INPUT[] inputs)
    {
        if (inputs.Length == 0)
        {
            return new InputSendResult(0, 0, 0);
        }

        uint sent = SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<INPUT>());
        int err = sent == inputs.Length ? 0 : Marshal.GetLastWin32Error();
        return new InputSendResult(sent, (uint)inputs.Length, err);
    }

    internal static INPUT[] BuildMouseInputs(short dx, short dy, short wheel, byte prevButtonsMask, byte newButtonsMask)
    {
        var list = new List<INPUT>(5);

        if (dx != 0 || dy != 0)
        {
            list.Add(CreateMouseInput(dx, dy, 0, MouseEventfMove));
        }

        uint buttonFlags = 0;
        buttonFlags |= TransitionFlag(prevButtonsMask, newButtonsMask, MouseEvent.ButtonLeft, MouseEventfLeftDown, MouseEventfLeftUp);
        buttonFlags |= TransitionFlag(prevButtonsMask, newButtonsMask, MouseEvent.ButtonRight, MouseEventfRightDown, MouseEventfRightUp);
        buttonFlags |= TransitionFlag(prevButtonsMask, newButtonsMask, MouseEvent.ButtonMiddle, MouseEventfMiddleDown, MouseEventfMiddleUp);

        if (buttonFlags != 0)
        {
            list.Add(CreateMouseInput(0, 0, 0, buttonFlags));
        }

        if (wheel != 0)
        {
            list.Add(CreateMouseInput(0, 0, unchecked((uint)(int)wheel), MouseEventfWheel));
        }

        return list.ToArray();
    }

    internal static INPUT[] BuildUnicodeTextInputs(string text)
    {
        var list = new List<INPUT>(text.Length * 2);

        for (int i = 0; i < text.Length; i++)
        {
            char c = text[i];
            if (c == '\r')
            {
                if (i + 1 < text.Length && text[i + 1] == '\n')
                {
                    i++;
                }
                list.Add(BuildVirtualKeyInput(VkReturn, isKeyUp: false, scanCode: 0x1C));
                list.Add(BuildVirtualKeyInput(VkReturn, isKeyUp: true, scanCode: 0x1C));
                continue;
            }
            if (c == '\n')
            {
                list.Add(BuildVirtualKeyInput(VkReturn, isKeyUp: false, scanCode: 0x1C));
                list.Add(BuildVirtualKeyInput(VkReturn, isKeyUp: true, scanCode: 0x1C));
                continue;
            }

            if (char.IsHighSurrogate(c) && i + 1 < text.Length && char.IsLowSurrogate(text[i + 1]))
            {
                char high = c;
                char low = text[++i];
                list.Add(CreateUnicodeInput(high, KeyEventfUnicode));
                list.Add(CreateUnicodeInput(low, KeyEventfUnicode));
                list.Add(CreateUnicodeInput(high, KeyEventfUnicode | KeyEventfKeyUp));
                list.Add(CreateUnicodeInput(low, KeyEventfUnicode | KeyEventfKeyUp));
                continue;
            }

            list.Add(CreateUnicodeInput(c, KeyEventfUnicode));
            list.Add(CreateUnicodeInput(c, KeyEventfUnicode | KeyEventfKeyUp));
        }

        return list.ToArray();
    }

    internal static INPUT BuildVirtualKeyInput(ushort vk, bool isKeyUp, ushort scanCode)
    {
        uint flags = 0;
        if (IsExtendedKey(vk))
        {
            flags |= KeyEventfExtendedKey;
        }
        if (isKeyUp)
        {
            flags |= KeyEventfKeyUp;
        }

        return new INPUT
        {
            type = InputKeyboard,
            u = new InputUnion
            {
                ki = new KEYBDINPUT
                {
                    wVk = vk,
                    wScan = scanCode,
                    dwFlags = flags,
                    time = 0,
                    dwExtraInfo = IntPtr.Zero
                }
            }
        };
    }

    private static INPUT CreateMouseInput(int dx, int dy, uint mouseData, uint flags) =>
        new()
        {
            type = InputMouse,
            u = new InputUnion
            {
                mi = new MOUSEINPUT
                {
                    dx = dx,
                    dy = dy,
                    mouseData = mouseData,
                    dwFlags = flags,
                    time = 0,
                    dwExtraInfo = IntPtr.Zero
                }
            }
        };

    private static INPUT CreateUnicodeInput(char codeUnit, uint flags) =>
        new()
        {
            type = InputKeyboard,
            u = new InputUnion
            {
                ki = new KEYBDINPUT
                {
                    wVk = 0,
                    wScan = codeUnit,
                    dwFlags = flags,
                    time = 0,
                    dwExtraInfo = IntPtr.Zero
                }
            }
        };

    private static uint TransitionFlag(byte prevMask, byte newMask, byte bit, uint downFlag, uint upFlag)
    {
        bool wasDown = (prevMask & bit) != 0;
        bool isDown = (newMask & bit) != 0;
        if (!wasDown && isDown) return downFlag;
        if (wasDown && !isDown) return upFlag;
        return 0;
    }

    internal static bool IsExtendedKey(ushort vk) => vk is
        0x21 or // VK_PRIOR
        0x22 or // VK_NEXT
        0x23 or // VK_END
        0x24 or // VK_HOME
        0x25 or // VK_LEFT
        0x26 or // VK_UP
        0x27 or // VK_RIGHT
        0x28 or // VK_DOWN
        0x2D or // VK_INSERT
        0x2E or // VK_DELETE
        0x5B or // VK_LWIN
        0x5C or // VK_RWIN
        0xA3 or // VK_RCONTROL
        0xA5 or // VK_RMENU
        0x6F;   // VK_DIVIDE
}
