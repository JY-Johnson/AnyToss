using System.Runtime.InteropServices;
using System.Text.Json;

namespace AnyToss;

// Executes strictly allowlisted remote pointer, keyboard, media, and lock actions for explicitly authorized paired peers.
internal static class RemoteInput {
    const uint INPUT_MOUSE = 0, INPUT_KEYBOARD = 1;
    const uint MOUSEEVENTF_MOVE = 0x0001, MOUSEEVENTF_LEFTDOWN = 0x0002, MOUSEEVENTF_LEFTUP = 0x0004,
               MOUSEEVENTF_RIGHTDOWN = 0x0008, MOUSEEVENTF_RIGHTUP = 0x0010, MOUSEEVENTF_WHEEL = 0x0800;
    const uint KEYEVENTF_KEYUP = 0x0002, KEYEVENTF_UNICODE = 0x0004;

    [StructLayout(LayoutKind.Sequential)]
    struct INPUT {
        public uint type;
        public InputUnion U;
    }
    [StructLayout(LayoutKind.Explicit)]
    struct InputUnion {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct MOUSEINPUT {
        public int dx, dy;
        public uint mouseData, dwFlags, time;
        public nint dwExtraInfo;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct KEYBDINPUT {
        public ushort wVk, wScan;
        public uint dwFlags, time;
        public nint dwExtraInfo;
    }

    [DllImport("user32.dll", SetLastError = true)]
    static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll", SetLastError = true)]
    static extern bool LockWorkStation();

    [DllImport("user32.dll", SetLastError = true)]
    internal static extern bool AddClipboardFormatListener(nint hwnd);

    [DllImport("user32.dll", SetLastError = true)]
    internal static extern bool RemoveClipboardFormatListener(nint hwnd);

    public static ushort? MapKey(string? name) => name?.ToLowerInvariant() switch {
        "enter" => 0x0D,
        "backspace" => 0x08,
        "escape" => 0x1B,
        "space" => 0x20,
        "tab" => 0x09,
        "left" => 0x25,
        "up" => 0x26,
        "right" => 0x27,
        "down" => 0x28,
        "mute" => 0xAD,
        "voldown" => 0xAE,
        "volup" => 0xAF,
        "next" => 0xB0,
        "prev" => 0xB1,
        "play" => 0xB3,
        _ => null
    };

    static void Dispatch(params INPUT[] items) {
        if (items.Length > 0) SendInput((uint)items.Length, items, Marshal.SizeOf<INPUT>());
    }

    static INPUT Mouse(uint flags, int dx = 0, int dy = 0, uint data = 0) => new() {
        type = INPUT_MOUSE,
        U = new InputUnion { mi = new MOUSEINPUT { dx = dx, dy = dy, mouseData = data, dwFlags = flags } }
    };

    static INPUT Key(ushort vk, bool up) => new() {
        type = INPUT_KEYBOARD,
        U = new InputUnion { ki = new KEYBDINPUT { wVk = vk, dwFlags = up ? KEYEVENTF_KEYUP : 0 } }
    };

    static INPUT Unicode(char ch, bool up) => new() {
        type = INPUT_KEYBOARD,
        U = new InputUnion { ki = new KEYBDINPUT { wScan = ch, dwFlags = KEYEVENTF_UNICODE | (up ? KEYEVENTF_KEYUP : 0) } }
    };

    public static bool Execute(JsonElement data) {
        string action = data.TryGetProperty("action", out var a) ? (a.GetString() ?? "") : "";
        switch (action) {
            case "move": {
                int dx = Math.Clamp(data.TryGetProperty("dx", out var x) ? x.GetInt32() : 0, -400, 400);
                int dy = Math.Clamp(data.TryGetProperty("dy", out var y) ? y.GetInt32() : 0, -400, 400);
                Dispatch(Mouse(MOUSEEVENTF_MOVE, dx, dy));
                return true;
            }
            case "click":
                Dispatch(Mouse(MOUSEEVENTF_LEFTDOWN), Mouse(MOUSEEVENTF_LEFTUP));
                return true;
            case "dclick":
                Dispatch(Mouse(MOUSEEVENTF_LEFTDOWN), Mouse(MOUSEEVENTF_LEFTUP),
                         Mouse(MOUSEEVENTF_LEFTDOWN), Mouse(MOUSEEVENTF_LEFTUP));
                return true;
            case "rclick":
                Dispatch(Mouse(MOUSEEVENTF_RIGHTDOWN), Mouse(MOUSEEVENTF_RIGHTUP));
                return true;
            case "scroll": {
                int dy = Math.Clamp(data.TryGetProperty("dy", out var y) ? y.GetInt32() : 0, -1200, 1200);
                Dispatch(Mouse(MOUSEEVENTF_WHEEL, 0, 0, unchecked((uint)dy)));
                return true;
            }
            case "key":
            case "media": {
                ushort? vk = MapKey(data.TryGetProperty("key", out var k) ? k.GetString() : null);
                if (vk is null) return false;
                Dispatch(Key(vk.Value, false), Key(vk.Value, true));
                return true;
            }
            case "text": {
                string text = data.TryGetProperty("text", out var t) ? (t.GetString() ?? "") : "";
                if (text.Length == 0 || text.Length > 512) return false;
                var list = new List<INPUT>(text.Length * 2);
                foreach (char ch in text) {
                    if (ch == '\r') continue;
                    if (ch == '\n') { list.Add(Key(0x0D, false)); list.Add(Key(0x0D, true)); }
                    else { list.Add(Unicode(ch, false)); list.Add(Unicode(ch, true)); }
                }
                Dispatch(list.ToArray());
                return true;
            }
            case "lock":
                return LockWorkStation();
            default:
                return false;
        }
    }
}
