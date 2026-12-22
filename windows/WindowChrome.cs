using System.Runtime.InteropServices;

namespace AnyToss;

// Native Win32/DWM frameless window chrome: removes the OS titlebar while preserving Win11 rounded corners, shadow, Aero Snap, and edge resizing.
internal static class WindowChrome {
    public const int WM_NCCALCSIZE = 0x0083;
    public const int WM_NCHITTEST = 0x0084;
    public const int WM_NCLBUTTONDOWN = 0x00A1;
    public const int HTCAPTION = 2;
    public const int HTLEFT = 10, HTRIGHT = 11, HTTOP = 12, HTTOPLEFT = 13, HTTOPRIGHT = 14, HTBOTTOM = 15, HTBOTTOMLEFT = 16, HTBOTTOMRIGHT = 17;
    const int DWMWA_WINDOW_CORNER_PREFERENCE = 33;
    const int DWMWCP_ROUND = 2;
    const int SM_CXSIZEFRAME = 32, SM_CYSIZEFRAME = 33, SM_CXPADDEDBORDER = 92;

    [StructLayout(LayoutKind.Sequential)]
    struct RECT { public int left, top, right, bottom; }

    [StructLayout(LayoutKind.Sequential)]
    struct NCCALCSIZE_PARAMS {
        public RECT rgrc0, rgrc1, rgrc2;
        public nint lppos;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct MARGINS { public int cxLeftWidth, cxRightWidth, cyTopHeight, cyBottomHeight; }

    [DllImport("dwmapi.dll")]
    static extern int DwmSetWindowAttribute(nint hwnd, int attr, ref int val, int size);

    [DllImport("dwmapi.dll")]
    static extern int DwmExtendFrameIntoClientArea(nint hwnd, ref MARGINS margins);

    [DllImport("user32.dll")]
    static extern bool ReleaseCapture();

    [DllImport("user32.dll")]
    static extern nint SendMessage(nint hwnd, int msg, nint wParam, nint lParam);

    [DllImport("user32.dll")]
    static extern int GetSystemMetrics(int nIndex);

    public static void ApplyRoundedShadow(nint hwnd) {
        try {
            int pref = DWMWCP_ROUND;
            DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, ref pref, sizeof(int));
            var m = new MARGINS { cxLeftWidth = 1, cxRightWidth = 1, cyTopHeight = 1, cyBottomHeight = 1 };
            DwmExtendFrameIntoClientArea(hwnd, ref m);
        } catch {}
    }

    public static void BeginDrag(nint hwnd) {
        ReleaseCapture();
        SendMessage(hwnd, WM_NCLBUTTONDOWN, HTCAPTION, 0);
    }

    public static bool HandleNcCalcSize(Form form, ref Message m) {
        if (m.WParam == nint.Zero) {
            m.Result = nint.Zero;
            return true;
        }
        var p = Marshal.PtrToStructure<NCCALCSIZE_PARAMS>(m.LParam);
        if (form.WindowState == FormWindowState.Maximized) {
            int pad = GetSystemMetrics(SM_CXPADDEDBORDER);
            int bx = GetSystemMetrics(SM_CXSIZEFRAME) + pad;
            int by = GetSystemMetrics(SM_CYSIZEFRAME) + pad;
            p.rgrc0.left += bx;
            p.rgrc0.top += by;
            p.rgrc0.right -= bx;
            p.rgrc0.bottom -= by;
        }
        Marshal.StructureToPtr(p, m.LParam, false);
        m.Result = nint.Zero;
        return true;
    }

    public static bool HandleNcHitTest(Form form, ref Message m) {
        if (form.WindowState == FormWindowState.Maximized) return false;
        int x = (short)(m.LParam.ToInt64() & 0xFFFF);
        int y = (short)((m.LParam.ToInt64() >> 16) & 0xFFFF);
        var pt = form.PointToClient(new Point(x, y));
        const int border = 6;
        bool left = pt.X < border, right = pt.X >= form.ClientSize.Width - border;
        bool top = pt.Y < border, bottom = pt.Y >= form.ClientSize.Height - border;
        if (top && left) { m.Result = HTTOPLEFT; return true; }
        if (top && right) { m.Result = HTTOPRIGHT; return true; }
        if (bottom && left) { m.Result = HTBOTTOMLEFT; return true; }
        if (bottom && right) { m.Result = HTBOTTOMRIGHT; return true; }
        if (left) { m.Result = HTLEFT; return true; }
        if (right) { m.Result = HTRIGHT; return true; }
        if (top) { m.Result = HTTOP; return true; }
        if (bottom) { m.Result = HTBOTTOM; return true; }
        return false;
    }
}
