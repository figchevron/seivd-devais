using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FigLabConsole
{
    internal static class Program
    {
        [STAThread]
        private static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            try
            {
                Application.Run(new MainForm());
            }
            catch (Exception ex)
            {
                MessageBox.Show(ex.ToString(), "FigLabConsole Error", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }
    }

    internal sealed class BufferedListView : ListView
    {
        public BufferedListView()
        {
            DoubleBuffered = true;
            BorderStyle = BorderStyle.None;
            FullRowSelect = true;
            HeaderStyle = ColumnHeaderStyle.Nonclickable;
            View = View.Details;
        }
    }

    internal sealed class BtDeviceItem
    {
        public ulong Address;
        public string Mac;
        public string Name;
        public uint MajorClass;
        public bool Remembered;
        public bool Connected;
        public string Status;
    }

    internal static class NativeBluetooth
    {
        private const int AF_BTH = 32;
        private const int SOCK_STREAM = 1;
        private const int BTHPROTO_RFCOMM = 3;
        private static readonly Guid OBEX_OBJECT_PUSH_UUID = new Guid("00001105-0000-1000-8000-00805F9B34FB");

        [StructLayout(LayoutKind.Sequential)]
        private struct SYSTEMTIME
        {
            public ushort wYear, wMonth, wDayOfWeek, wDay, wHour, wMinute, wSecond, wMilliseconds;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct BLUETOOTH_DEVICE_INFO
        {
            public int dwSize;
            public ulong Address;
            public uint ulClassofDevice;
            [MarshalAs(UnmanagedType.Bool)] public bool fConnected;
            [MarshalAs(UnmanagedType.Bool)] public bool fRemembered;
            [MarshalAs(UnmanagedType.Bool)] public bool fAuthenticated;
            public SYSTEMTIME stLastSeen;
            public SYSTEMTIME stLastUsed;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 248)]
            public string szName;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct BLUETOOTH_DEVICE_SEARCH_PARAMS
        {
            public int dwSize;
            [MarshalAs(UnmanagedType.Bool)] public bool fReturnAuthenticated;
            [MarshalAs(UnmanagedType.Bool)] public bool fReturnRemembered;
            [MarshalAs(UnmanagedType.Bool)] public bool fReturnUnknown;
            [MarshalAs(UnmanagedType.Bool)] public bool fReturnConnected;
            [MarshalAs(UnmanagedType.Bool)] public bool fIssueInquiry;
            public byte cTimeoutMultiplier;
            public IntPtr hRadio;
        }

        [StructLayout(LayoutKind.Sequential, Pack = 1)]
        private struct SOCKADDR_BTH
        {
            public ushort addressFamily;
            public ulong btAddr;
            public Guid serviceClassId;
            public uint port;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct WSAData
        {
            public ushort wVersion;
            public ushort wHighVersion;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 257)] public string szDescription;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 129)] public string szSystemStatus;
            public ushort iMaxSockets;
            public ushort iMaxUdpDg;
            public IntPtr lpVendorInfo;
        }

        [DllImport("bthprops.cpl", SetLastError = true)]
        private static extern IntPtr BluetoothFindFirstDevice(ref BLUETOOTH_DEVICE_SEARCH_PARAMS pbtsp, ref BLUETOOTH_DEVICE_INFO pbtdi);

        [DllImport("bthprops.cpl", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool BluetoothFindNextDevice(IntPtr hFind, ref BLUETOOTH_DEVICE_INFO pbtdi);

        [DllImport("bthprops.cpl", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool BluetoothFindDeviceClose(IntPtr hFind);

        [DllImport("ws2_32.dll", SetLastError = true)]
        private static extern int WSAStartup(ushort wVersionRequested, out WSAData lpWSAData);

        [DllImport("ws2_32.dll", SetLastError = true)]
        private static extern IntPtr socket(int af, int type, int protocol);

        [DllImport("ws2_32.dll", SetLastError = true)]
        private static extern int connect(IntPtr s, ref SOCKADDR_BTH name, int namelen);

        [DllImport("ws2_32.dll", SetLastError = true)]
        private static extern int send(IntPtr s, byte[] buf, int len, int flags);

        [DllImport("ws2_32.dll", SetLastError = true)]
        private static extern int recv(IntPtr s, byte[] buf, int len, int flags);

        [DllImport("ws2_32.dll", SetLastError = true)]
        private static extern int closesocket(IntPtr s);

        [DllImport("ws2_32.dll")]
        private static extern int WSAGetLastError();

        [DllImport("ws2_32.dll", SetLastError = true)]
        private static extern int setsockopt(IntPtr s, int level, int optname, ref int optval, int optlen);

        private const int SOL_SOCKET = 0xffff;
        private const int SO_RCVTIMEO = 0x1006;
        private const int SO_SNDTIMEO = 0x1005;
        private const int SOL_RFCOMM = BTHPROTO_RFCOMM;
        private const int SO_BTH_AUTHENTICATE = unchecked((int)0x80000001);
        private const int SO_BTH_ENCRYPT = 0x00000002;

        static NativeBluetooth()
        {
            WSAData d;
            WSAStartup(0x0202, out d);
        }

        public static string FormatMac(ulong addr)
        {
            byte[] b = BitConverter.GetBytes(addr);
            return string.Format("{0:X2}:{1:X2}:{2:X2}:{3:X2}:{4:X2}:{5:X2}", b[5], b[4], b[3], b[2], b[1], b[0]);
        }

        public static List<BtDeviceItem> DiscoverDevices(bool activeInquiry)
        {
            var list = new List<BtDeviceItem>();
            var seen = new HashSet<ulong>();

            var sp = new BLUETOOTH_DEVICE_SEARCH_PARAMS
            {
                dwSize = Marshal.SizeOf(typeof(BLUETOOTH_DEVICE_SEARCH_PARAMS)),
                fReturnAuthenticated = true,
                fReturnRemembered = true,
                fReturnUnknown = true,
                fReturnConnected = true,
                fIssueInquiry = activeInquiry,
                cTimeoutMultiplier = 3,
                hRadio = IntPtr.Zero
            };

            var di = new BLUETOOTH_DEVICE_INFO
            {
                dwSize = Marshal.SizeOf(typeof(BLUETOOTH_DEVICE_INFO))
            };

            IntPtr hFind = BluetoothFindFirstDevice(ref sp, ref di);
            if (hFind == IntPtr.Zero) return list;

            try
            {
                do
                {
                    if (seen.Add(di.Address))
                    {
                        uint major = (di.ulClassofDevice >> 8) & 0x1F;
                        list.Add(new BtDeviceItem
                        {
                            Address = di.Address,
                            Mac = FormatMac(di.Address),
                            Name = string.IsNullOrWhiteSpace(di.szName) ? "(ללא שם)" : di.szName.Trim(),
                            MajorClass = major,
                            Remembered = di.fRemembered,
                            Connected = di.fConnected,
                            Status = di.fRemembered ? "מזווג" : "גלוי"
                        });
                    }
                    di = new BLUETOOTH_DEVICE_INFO { dwSize = Marshal.SizeOf(typeof(BLUETOOTH_DEVICE_INFO)) };
                } while (BluetoothFindNextDevice(hFind, ref di));
            }
            finally
            {
                BluetoothFindDeviceClose(hFind);
            }

            return list;
        }

        public static void SendFileObexOpp(ulong btAddress, string filePath, Action<string> log)
        {
            if (!File.Exists(filePath))
                throw new FileNotFoundException("APK not found", filePath);

            byte[] fileBytes = File.ReadAllBytes(filePath);
            string fileName = Path.GetFileName(filePath);

            IntPtr sock = socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM);
            if (sock == IntPtr.Zero || sock == new IntPtr(-1))
                throw new Exception("socket(AF_BTH) failed, WSA=" + WSAGetLastError());

            try
            {
                int timeoutMs = 20000;
                setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, ref timeoutMs, 4);
                setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, ref timeoutMs, 4);
                int zero = 0;
                setsockopt(sock, SOL_RFCOMM, SO_BTH_AUTHENTICATE, ref zero, 4);
                setsockopt(sock, SOL_RFCOMM, SO_BTH_ENCRYPT, ref zero, 4);

                var sa = new SOCKADDR_BTH
                {
                    addressFamily = AF_BTH,
                    btAddr = btAddress,
                    serviceClassId = OBEX_OBJECT_PUSH_UUID,
                    port = 0
                };

                int rc = connect(sock, ref sa, Marshal.SizeOf(typeof(SOCKADDR_BTH)));
                if (rc != 0)
                    throw new Exception("לא זמין (WSA=" + WSAGetLastError() + ")");

                byte[] connectPkt = new byte[] { 0x80, 0x00, 0x07, 0x10, 0x00, 0x10, 0x00 };
                byte[] resp = SendAndRecvObex(sock, connectPkt);
                if (resp[0] != 0xA0)
                    throw new Exception(string.Format("CONNECT נדחה: 0x{0:X2}", resp[0]));

                int maxRemotePkt = (resp.Length >= 7) ? ((resp[5] << 8) | resp[6]) : 1024;
                if (maxRemotePkt < 255) maxRemotePkt = 255;
                if (maxRemotePkt > 4096) maxRemotePkt = 4096;

                byte[] nameUtf16 = Encoding.BigEndianUnicode.GetBytes(fileName + "\0");
                int nameHdrLen = 3 + nameUtf16.Length;
                var hdrList = new List<byte>();
                hdrList.Add(0x01);
                hdrList.Add((byte)(nameHdrLen >> 8));
                hdrList.Add((byte)(nameHdrLen & 0xFF));
                hdrList.AddRange(nameUtf16);

                hdrList.Add(0xC3);
                int len = fileBytes.Length;
                hdrList.Add((byte)((len >> 24) & 0xFF));
                hdrList.Add((byte)((len >> 16) & 0xFF));
                hdrList.Add((byte)((len >> 8) & 0xFF));
                hdrList.Add((byte)(len & 0xFF));

                int offset = 0;
                bool first = true;
                while (offset < fileBytes.Length || first)
                {
                    var pkt = new List<byte> { 0x02, 0x00, 0x00 };
                    if (first)
                    {
                        pkt.AddRange(hdrList);
                        first = false;
                    }

                    int avail = Math.Max(1, maxRemotePkt - pkt.Count - 3);
                    int chunk = Math.Min(avail, fileBytes.Length - offset);
                    bool isLast = (offset + chunk >= fileBytes.Length);

                    pkt[0] = isLast ? (byte)0x82 : (byte)0x02;
                    pkt.Add(isLast ? (byte)0x49 : (byte)0x48);
                    int bodyHdrLen = 3 + chunk;
                    pkt.Add((byte)(bodyHdrLen >> 8));
                    pkt.Add((byte)(bodyHdrLen & 0xFF));
                    for (int i = 0; i < chunk; i++)
                        pkt.Add(fileBytes[offset + i]);

                    int totalPktLen = pkt.Count;
                    pkt[1] = (byte)(totalPktLen >> 8);
                    pkt[2] = (byte)(totalPktLen & 0xFF);

                    byte[] putResp = SendAndRecvObex(sock, pkt.ToArray());
                    byte code = putResp[0];
                    if (isLast)
                    {
                        if (code != 0xA0)
                            throw new Exception(string.Format("נדחה: 0x{0:X2}", code));
                    }
                    else if (code != 0x90 && code != 0xA0)
                    {
                        throw new Exception(string.Format("שגיאת העברה: 0x{0:X2}", code));
                    }

                    offset += chunk;
                }

                try { SendAndRecvObex(sock, new byte[] { 0x81, 0x00, 0x03 }); } catch { }
                log("✓ נשלח (" + fileBytes.Length + " B)");
            }
            finally
            {
                closesocket(sock);
            }
        }

        private static byte[] SendAndRecvObex(IntPtr sock, byte[] data)
        {
            int sent = 0;
            while (sent < data.Length)
            {
                byte[] slice = new byte[data.Length - sent];
                Buffer.BlockCopy(data, sent, slice, 0, slice.Length);
                int n = send(sock, slice, slice.Length, 0);
                if (n <= 0) throw new Exception("send WSA=" + WSAGetLastError());
                sent += n;
            }

            byte[] hdr = new byte[3];
            ReadExact(sock, hdr, 3);
            int pktLen = (hdr[1] << 8) | hdr[2];
            if (pktLen < 3 || pktLen > 65535) throw new Exception("OBEX פגום");
            byte[] full = new byte[pktLen];
            Buffer.BlockCopy(hdr, 0, full, 0, 3);
            if (pktLen > 3)
            {
                byte[] rest = new byte[pktLen - 3];
                ReadExact(sock, rest, rest.Length);
                Buffer.BlockCopy(rest, 0, full, 3, rest.Length);
            }
            return full;
        }

        private static void ReadExact(IntPtr sock, byte[] buf, int count)
        {
            int read = 0;
            while (read < count)
            {
                byte[] tmp = new byte[count - read];
                int n = recv(sock, tmp, tmp.Length, 0);
                if (n <= 0) throw new Exception("Timeout, WSA=" + WSAGetLastError());
                Buffer.BlockCopy(tmp, 0, buf, read, n);
                read += n;
            }
        }
    }

    internal sealed class MainForm : Form
    {
        private static readonly Color BgMain = Color.FromArgb(11, 17, 32);
        private static readonly Color BgCard = Color.FromArgb(17, 24, 39);
        private static readonly Color BgList = Color.FromArgb(22, 31, 48);
        private static readonly Color BgHeader = Color.FromArgb(15, 23, 42);

        private readonly string repoRoot;
        private string selectedApkPath = "";
        private readonly Label lblStats = new Label();
        private readonly Label lblApkBadge = new Label();
        private readonly CheckBox chkOnlyPhones = new CheckBox();
        private readonly CheckBox chkOnlyNew = new CheckBox();
        private readonly Button btnBrowseApk = new Button();
        private readonly Button btnBtScan = new Button();
        private readonly Button btnBtAuto = new Button();
        private readonly Button btnBtSendSelected = new Button();
        private readonly Button btnBtRetryFailed = new Button();
        private readonly Button btnBtClear = new Button();
        private readonly Button btnFsquirt = new Button();
        private readonly BufferedListView lvBt = new BufferedListView();

        private readonly ComboBox cmbTargetFlash = new ComboBox();
        private readonly Button btnUsbWatch = new Button();
        private readonly BufferedListView lvUsb = new BufferedListView();
        private readonly TextBox txtLog = new TextBox();

        private readonly ConcurrentDictionary<ulong, string> btSentState = new ConcurrentDictionary<ulong, string>();
        private readonly ConcurrentDictionary<ulong, DateTime> btNextRetryAt = new ConcurrentDictionary<ulong, DateTime>();
        private readonly ConcurrentDictionary<ulong, bool> btSendingNow = new ConcurrentDictionary<ulong, bool>();
        private readonly SemaphoreSlim btConnectSlots = new SemaphoreSlim(6, 6);
        private readonly Dictionary<string, ListViewItem> usbRows = new Dictionary<string, ListViewItem>();

        private volatile bool btAutoRunning = false;
        private CancellationTokenSource btCts;
        private Process usbProc;

        public MainForm()
        {
            repoRoot = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\');
            Text = "FIG-H52 Lab Console";
            try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch { }
            AutoScaleMode = AutoScaleMode.Dpi;
            DoubleBuffered = true;
            Size = new Size(1080, 650);
            MinimumSize = new Size(820, 480);
            StartPosition = FormStartPosition.CenterScreen;
            RightToLeft = RightToLeft.Yes;
            RightToLeftLayout = true;
            BackColor = BgMain;
            ForeColor = Color.FromArgb(241, 245, 249);
            Font = new Font("Segoe UI", 8.8f);

            BuildLayout();
            LoadDefaults();
            Shown += (s, e) => Task.Run(() => ScanOnce(true, false));
            FormClosing += (s, e) => StopAllBackground();
        }

        private void BuildLayout()
        {
            var root = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 1,
                RowCount = 3,
                Padding = new Padding(6)
            };
            root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.RowStyles.Add(new RowStyle(SizeType.Percent, 76f));
            root.RowStyles.Add(new RowStyle(SizeType.Percent, 24f));

            // === Top Compact Header ===
            var hdr = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                AutoSize = true,
                ColumnCount = 2,
                BackColor = BgHeader,
                Padding = new Padding(8, 5, 8, 5),
                Margin = new Padding(0, 0, 0, 5)
            };
            hdr.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
            hdr.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));

            var lblTitle = new Label
            {
                Text = "FIG-H52 — עמדת בלוטוס + צריבה מקבילית",
                AutoSize = true,
                Font = new Font("Segoe UI", 10f, FontStyle.Bold),
                ForeColor = Color.FromArgb(56, 189, 248),
                Anchor = AnchorStyles.Right | AnchorStyles.Top
            };
            lblStats.Text = "טלפונים: 0 | נשלחו: 0 | USB: 0";
            lblStats.AutoSize = true;
            lblStats.ForeColor = Color.FromArgb(148, 163, 184);
            lblStats.Anchor = AnchorStyles.Left | AnchorStyles.Top;

            hdr.Controls.Add(lblTitle, 0, 0);
            hdr.Controls.Add(lblStats, 1, 0);

            // === Middle: Side-by-Side (Bluetooth | USB) ===
            var cols = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 2,
                RowCount = 1,
                Margin = new Padding(0, 0, 0, 5)
            };
            cols.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 54f));
            cols.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 46f));
            cols.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            // --- Left/Right Card 1: Bluetooth ---
            TableLayoutPanel btBody;
            var btCard = CreateCard("בלוטוס אוטומטי (OBEX OPP)", Color.FromArgb(56, 189, 248), out btBody);
            var btTools = new FlowLayoutPanel
            {
                Dock = DockStyle.Top,
                AutoSize = true,
                AutoSizeMode = AutoSizeMode.GrowAndShrink,
                WrapContents = true,
                Margin = new Padding(0, 0, 0, 4)
            };

            lblApkBadge.AutoSize = true;
            lblApkBadge.BackColor = Color.FromArgb(30, 41, 59);
            lblApkBadge.ForeColor = Color.FromArgb(125, 211, 252);
            lblApkBadge.Padding = new Padding(6, 4, 6, 4);
            lblApkBadge.Margin = new Padding(2, 2, 2, 2);

            StyleBtn(btnBrowseApk, "קובץ", Color.FromArgb(51, 65, 85));
            btnBrowseApk.Click += (s, e) => BrowseApk();

            StyleBtn(btnBtAuto, "הפעל אוטומטי", Color.FromArgb(16, 185, 129));
            btnBtAuto.Click += (s, e) => ToggleBtAuto();

            StyleBtn(btnBtScan, "סרוק", Color.FromArgb(59, 130, 246));
            btnBtScan.Click += (s, e) => Task.Run(() => ScanOnce(true, false));

            StyleBtn(btnBtSendSelected, "שלח למסומנים", Color.FromArgb(14, 165, 233));
            btnBtSendSelected.Click += (s, e) => SendToSelected();

            StyleBtn(btnBtRetryFailed, "שלח לנכשלים", Color.FromArgb(217, 119, 6));
            btnBtRetryFailed.Click += (s, e) => RetryAllFailed();

            StyleBtn(btnBtClear, "אפס", Color.FromArgb(51, 65, 85));
            btnBtClear.Click += (s, e) => { btSentState.Clear(); btNextRetryAt.Clear(); RefreshStats(); AppendLog("היסטוריית בלוטוס אופסה."); };

            StyleBtn(btnFsquirt, "אשף", Color.FromArgb(71, 85, 105));
            btnFsquirt.Click += (s, e) => LaunchFsquirt();

            chkOnlyPhones.Text = "טלפונים בלבד";
            chkOnlyPhones.Checked = true;
            chkOnlyPhones.AutoSize = true;
            chkOnlyPhones.Margin = new Padding(4, 5, 4, 2);

            chkOnlyNew.Text = "דלג על מזווגים";
            chkOnlyNew.Checked = true;
            chkOnlyNew.AutoSize = true;
            chkOnlyNew.Margin = new Padding(2, 5, 2, 2);

            btTools.Controls.AddRange(new Control[]
            {
                btnBtAuto, btnBtScan, btnBtSendSelected, btnBtRetryFailed,
                btnBrowseApk, btnBtClear, btnFsquirt, lblApkBadge, chkOnlyPhones, chkOnlyNew
            });

            lvBt.Dock = DockStyle.Fill;
            lvBt.CheckBoxes = true;
            lvBt.BackColor = BgList;
            lvBt.ForeColor = Color.White;
            lvBt.Columns.Add("מכשיר", 130);
            lvBt.Columns.Add("MAC", 115);
            lvBt.Columns.Add("מצב", 70);
            lvBt.Columns.Add("סטטוס", 190);
            lvBt.DoubleClick += (s, e) => SendToSelected();
            var btMenu = new ContextMenuStrip();
            btMenu.Items.Add("שלח שוב למכשיר זה", null, (s, e) => SendToSelected());
            lvBt.ContextMenuStrip = btMenu;

            btBody.Controls.Add(lvBt, 0, 1);
            btBody.Controls.Add(btTools, 0, 0);

            // --- Card 2: USB Parallel ---
            TableLayoutPanel usbBody;
            var usbCard = CreateCard("צריבה מקבילית ב-USB (עד 20)", Color.FromArgb(74, 222, 128), out usbBody);
            var usbTools = new FlowLayoutPanel
            {
                Dock = DockStyle.Top,
                AutoSize = true,
                AutoSizeMode = AutoSizeMode.GrowAndShrink,
                WrapContents = true,
                Margin = new Padding(0, 0, 0, 4)
            };

            cmbTargetFlash.DropDownStyle = ComboBoxStyle.DropDownList;
            cmbTargetFlash.Width = 220;
            cmbTargetFlash.Margin = new Padding(2, 3, 4, 2);

            StyleBtn(btnUsbWatch, "הפעל מעקב USB", Color.FromArgb(16, 185, 129));
            btnUsbWatch.Click += (s, e) => ToggleUsbWatch();
            usbTools.Controls.AddRange(new Control[] { btnUsbWatch, cmbTargetFlash });

            lvUsb.Dock = DockStyle.Fill;
            lvUsb.BackColor = BgList;
            lvUsb.ForeColor = Color.White;
            lvUsb.Columns.Add("Serial", 125);
            lvUsb.Columns.Add("סטטוס", 75);
            lvUsb.Columns.Add("פירוט", 210);
            lvUsb.DoubleClick += (s, e) =>
            {
                if (lvUsb.SelectedItems.Count > 0)
                {
                    string p = lvUsb.SelectedItems[0].Tag as string;
                    if (!string.IsNullOrEmpty(p) && File.Exists(p))
                        Process.Start("notepad.exe", p);
                }
            };

            usbBody.Controls.Add(lvUsb, 0, 1);
            usbBody.Controls.Add(usbTools, 0, 0);

            cols.Controls.Add(btCard, 0, 0);
            cols.Controls.Add(usbCard, 1, 0);

            // === Bottom Compact Log ===
            txtLog.Dock = DockStyle.Fill;
            txtLog.Multiline = true;
            txtLog.ReadOnly = true;
            txtLog.BorderStyle = BorderStyle.None;
            txtLog.ScrollBars = ScrollBars.Vertical;
            txtLog.BackColor = Color.FromArgb(6, 10, 20);
            txtLog.ForeColor = Color.FromArgb(148, 163, 184);
            txtLog.Font = new Font("Consolas", 8.5f);

            root.Controls.Add(hdr, 0, 0);
            root.Controls.Add(cols, 0, 1);
            root.Controls.Add(txtLog, 0, 2);
            Controls.Add(root);
        }

        private Panel CreateCard(string title, Color accent, out TableLayoutPanel body)
        {
            var card = new Panel
            {
                Dock = DockStyle.Fill,
                BackColor = BgCard,
                Padding = new Padding(6),
                Margin = new Padding(3)
            };
            var outer = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 1,
                RowCount = 2
            };
            outer.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            outer.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            outer.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            var lbl = new Label
            {
                Text = title,
                AutoSize = true,
                Font = new Font("Segoe UI", 9.2f, FontStyle.Bold),
                ForeColor = accent,
                Margin = new Padding(0, 0, 0, 4)
            };
            body = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 1,
                RowCount = 2
            };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            body.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            outer.Controls.Add(lbl, 0, 0);
            outer.Controls.Add(body, 0, 1);
            card.Controls.Add(outer);
            return card;
        }

        private static void StyleBtn(Button b, string text, Color bg)
        {
            b.Text = text;
            b.AutoSize = true;
            b.FlatStyle = FlatStyle.Flat;
            b.FlatAppearance.BorderSize = 0;
            b.BackColor = bg;
            b.ForeColor = Color.White;
            b.Cursor = Cursors.Hand;
            b.Padding = new Padding(6, 2, 6, 2);
            b.Margin = new Padding(2);
        }

        private void BrowseApk()
        {
            using (var ofd = new OpenFileDialog { Filter = "APK Files (*.apk)|*.apk|All Files (*.*)|*.*" })
            {
                if (ofd.ShowDialog() == DialogResult.OK) SetSelectedApk(ofd.FileName);
            }
        }

        private void SetSelectedApk(string path)
        {
            selectedApkPath = path ?? "";
            if (File.Exists(selectedApkPath))
            {
                long kb = Math.Max(1, new FileInfo(selectedApkPath).Length / 1024);
                lblApkBadge.Text = Path.GetFileName(selectedApkPath) + " (" + kb + " KB)";
            }
            else
            {
                lblApkBadge.Text = "(חסר APK)";
            }
        }

        private void LoadDefaults()
        {
            SetSelectedApk(Path.Combine(repoRoot, "fig-helper.apk"));

            string flashRel = Path.Combine(repoRoot, @"flash\build\outputs\apk\release\flash-release.apk");
            string flashNano = Path.Combine(repoRoot, "flash-nano.apk");
            if (File.Exists(flashRel)) cmbTargetFlash.Items.Add(new FlashChoice("flash-release.apk (24 KB)", flashRel));
            if (File.Exists(flashNano)) cmbTargetFlash.Items.Add(new FlashChoice("flash-nano.apk (10 KB)", flashNano));
            if (cmbTargetFlash.Items.Count > 0) cmbTargetFlash.SelectedIndex = 0;

            AppendLog("מוכן. קובץ בלוטוס: " + selectedApkPath);
        }

        private sealed class FlashChoice
        {
            public readonly string Label;
            public readonly string FullPath;
            public FlashChoice(string l, string p) { Label = l; FullPath = p; }
            public override string ToString() { return Label; }
        }

        private void ToggleBtAuto()
        {
            if (btAutoRunning)
            {
                btAutoRunning = false;
                if (btCts != null) btCts.Cancel();
                btnBtAuto.Text = "הפעל אוטומטי";
                btnBtAuto.BackColor = Color.FromArgb(16, 185, 129);
                AppendLog("בלוטוס אוטומטי הופסק.");
                return;
            }

            if (!File.Exists(selectedApkPath))
            {
                MessageBox.Show("קובץ APK לא נמצא: " + selectedApkPath);
                return;
            }

            btAutoRunning = true;
            btCts = new CancellationTokenSource();
            btnBtAuto.Text = "עצור אוטומטי";
            btnBtAuto.BackColor = Color.FromArgb(220, 38, 38);
            AppendLog("בלוטוס אוטומטי פעיל...");

            var ct = btCts.Token;
            Task.Run(async () =>
            {
                try { ScanOnce(false, true); } catch { }
                while (!ct.IsCancellationRequested)
                {
                    try { ScanOnce(true, true); }
                    catch (Exception ex) { AppendLog("[BT ERR] " + ex.Message); }
                    try { await Task.Delay(1500, ct); } catch { break; }
                }
            }, ct);
        }

        private void ScanOnce(bool activeInquiry, bool autoSend)
        {
            if (activeInquiry)
            {
                AppendLog("[BT] סורק מכשירים גלויים...");
                BeginInvoke(new Action(() => btnBtScan.Text = "סורק..."));
            }
            var devices = NativeBluetooth.DiscoverDevices(activeInquiry);
            if (activeInquiry)
            {
                BeginInvoke(new Action(() => btnBtScan.Text = "סרוק"));
            }
            bool onlyPhones = true;
            bool skipRemembered = true;
            int shownCount = 0;
            Invoke(new Action(() =>
            {
                onlyPhones = chkOnlyPhones.Checked;
                skipRemembered = chkOnlyNew.Checked;
                lvBt.BeginUpdate();
                var checkedMacs = new HashSet<string>();
                foreach (ListViewItem it in lvBt.Items)
                    if (it.Checked) checkedMacs.Add(it.SubItems[1].Text);

                lvBt.Items.Clear();
                foreach (var d in devices)
                {
                    if (onlyPhones && d.MajorClass != 0x02) continue;
                    shownCount++;
                    string st;
                    if (!btSentState.TryGetValue(d.Address, out st)) st = d.Status;

                    var item = new ListViewItem(d.Name);
                    item.SubItems.Add(d.Mac);
                    item.SubItems.Add(d.Remembered ? "מזווג" : "גלוי");
                    item.SubItems.Add(st);
                    item.Tag = d;
                    item.Checked = checkedMacs.Contains(d.Mac);
                    ApplyBtRowColor(item, st);
                    lvBt.Items.Add(item);
                }
                lvBt.EndUpdate();
                RefreshStats();
            }));
            if (activeInquiry) AppendLog("[BT] סריקה הסתיימה: " + shownCount + " טלפונים.");

            if (!autoSend) return;

            string apk = selectedApkPath;
            foreach (var d in devices)
            {
                if (onlyPhones && d.MajorClass != 0x02) continue;
                if (skipRemembered && d.Remembered && !d.Connected) continue;
                string existing;
                if (btSentState.TryGetValue(d.Address, out existing) && existing.StartsWith("נשלח"))
                    continue;
                DateTime nextRetry;
                if (btNextRetryAt.TryGetValue(d.Address, out nextRetry) && DateTime.UtcNow < nextRetry)
                    continue;
                if (!btSendingNow.TryAdd(d.Address, true))
                    continue;

                var target = d;
                Task.Run(() => PushBtToDevice(target, apk));
            }
        }

        private void SendToSelected()
        {
            if (!File.Exists(selectedApkPath)) { MessageBox.Show("קובץ APK לא נמצא."); return; }
            var targets = new List<BtDeviceItem>();
            foreach (ListViewItem item in lvBt.Items)
                if (item.Checked || item.Selected) targets.Add((BtDeviceItem)item.Tag);

            foreach (var d in targets)
            {
                DateTime dummyDt;
                btNextRetryAt.TryRemove(d.Address, out dummyDt);
                if (btSendingNow.TryAdd(d.Address, true))
                {
                    var t = d;
                    Task.Run(() => PushBtToDevice(t, selectedApkPath));
                }
            }
        }

        private void RetryAllFailed()
        {
            if (!File.Exists(selectedApkPath)) { MessageBox.Show("קובץ APK לא נמצא."); return; }
            int count = 0;
            foreach (ListViewItem item in lvBt.Items)
            {
                var d = (BtDeviceItem)item.Tag;
                string st;
                if (btSentState.TryGetValue(d.Address, out st) && st.StartsWith("שגיאה"))
                {
                    DateTime dummyDt;
                    btNextRetryAt.TryRemove(d.Address, out dummyDt);
                    if (btSendingNow.TryAdd(d.Address, true))
                    {
                        count++;
                        var t = d;
                        Task.Run(() => PushBtToDevice(t, selectedApkPath));
                    }
                }
            }
            AppendLog(count > 0 ? "שולח שוב ל-" + count + " נכשלים..." : "אין נכשלים לשליחה חוזרת.");
        }

        private void PushBtToDevice(BtDeviceItem dev, string apkPath)
        {
            bool slotAcquired = false;
            try
            {
                btConnectSlots.Wait();
                slotAcquired = true;
                btSentState[dev.Address] = "שולח...";
                UpdateBtRowStatus(dev.Mac, "שולח...");
                AppendLog("[BT -> " + dev.Name + "] שולח " + Path.GetFileName(apkPath) + "...");
                NativeBluetooth.SendFileObexOpp(dev.Address, apkPath, msg => AppendLog("[BT -> " + dev.Name + "] " + msg));
                btSentState[dev.Address] = "נשלח ✓ " + DateTime.Now.ToString("HH:mm:ss");
                DateTime dummyDt;
                btNextRetryAt.TryRemove(dev.Address, out dummyDt);
                UpdateBtRowStatus(dev.Mac, btSentState[dev.Address]);
            }
            catch (Exception ex)
            {
                string err = "שגיאה: " + ex.Message;
                btSentState[dev.Address] = err;
                btNextRetryAt[dev.Address] = DateTime.UtcNow.AddSeconds(15);
                UpdateBtRowStatus(dev.Mac, err);
                AppendLog("[BT -> " + dev.Name + "] ✗ " + ex.Message);
            }
            finally
            {
                if (slotAcquired) btConnectSlots.Release();
                bool dummy;
                btSendingNow.TryRemove(dev.Address, out dummy);
            }
        }

        private static void ApplyBtRowColor(ListViewItem item, string status)
        {
            if (status.StartsWith("נשלח")) item.BackColor = Color.FromArgb(6, 78, 59);
            else if (status.StartsWith("שגיאה")) item.BackColor = Color.FromArgb(127, 29, 29);
            else if (status.StartsWith("שולח")) item.BackColor = Color.FromArgb(30, 58, 138);
            else item.BackColor = BgList;
        }

        private void UpdateBtRowStatus(string mac, string status)
        {
            if (IsDisposed || !IsHandleCreated) return;
            BeginInvoke(new Action(() =>
            {
                foreach (ListViewItem item in lvBt.Items)
                {
                    if (item.SubItems[1].Text == mac)
                    {
                        item.SubItems[3].Text = status;
                        ApplyBtRowColor(item, status);
                        break;
                    }
                }
                RefreshStats();
            }));
        }

        private void LaunchFsquirt()
        {
            if (File.Exists(selectedApkPath))
                Process.Start("fsquirt.exe", "-send \"" + selectedApkPath + "\"");
        }

        private void ToggleUsbWatch()
        {
            if (usbProc != null && !usbProc.HasExited)
            {
                try { usbProc.Kill(); } catch { }
                usbProc = null;
                btnUsbWatch.Text = "הפעל מעקב USB";
                btnUsbWatch.BackColor = Color.FromArgb(16, 185, 129);
                AppendLog("מעקב USB הופסק.");
                return;
            }

            string script = Path.Combine(repoRoot, "provision_parallel.ps1");
            if (!File.Exists(script)) { MessageBox.Show("provision_parallel.ps1 לא נמצא."); return; }

            var choice = cmbTargetFlash.SelectedItem as FlashChoice;
            string flashArg = choice != null ? " -FlashApk \"" + choice.FullPath + "\"" : "";

            var psi = new ProcessStartInfo
            {
                FileName = "powershell.exe",
                Arguments = "-NoProfile -ExecutionPolicy Bypass -File \"" + script + "\"" + flashArg + " -Watch",
                WorkingDirectory = repoRoot,
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8
            };

            usbProc = new Process { StartInfo = psi, EnableRaisingEvents = true };
            usbProc.OutputDataReceived += (s, e) => { if (e.Data != null) HandleUsbLine(e.Data); };
            usbProc.ErrorDataReceived += (s, e) => { if (e.Data != null) AppendLog("[USB ERR] " + e.Data); };
            usbProc.Start();
            usbProc.BeginOutputReadLine();
            usbProc.BeginErrorReadLine();

            btnUsbWatch.Text = "עצור מעקב USB";
            btnUsbWatch.BackColor = Color.FromArgb(220, 38, 38);
            AppendLog("מעקב USB פעיל (-Watch).");
        }

        private void HandleUsbLine(string line)
        {
            AppendLog("[USB] " + line);
            if (line.StartsWith("[+] Dispatched "))
            {
                string rest = line.Substring(15);
                int idx = rest.IndexOf(" (Log: ");
                if (idx > 0)
                {
                    string serial = rest.Substring(0, idx).Trim();
                    string logPath = rest.Substring(idx + 7).TrimEnd(')');
                    UpsertUsbRow(serial, "מעבד...", "צורב...", logPath);
                }
            }
            else if (line.StartsWith("[*] "))
            {
                string rest = line.Substring(4);
                int arrow = rest.IndexOf(" -> ");
                if (arrow > 0)
                {
                    string serial = rest.Substring(0, arrow).Trim();
                    string after = rest.Substring(arrow + 4);
                    int colon = after.IndexOf(':');
                    string st = colon > 0 ? after.Substring(0, colon).Trim() : after;
                    string detail = colon > 0 ? after.Substring(colon + 1).Trim() : "";
                    UpsertUsbRow(serial, st, detail, null);
                }
            }
        }

        private void UpsertUsbRow(string serial, string status, string detail, string logPath)
        {
            if (IsDisposed || !IsHandleCreated) return;
            BeginInvoke(new Action(() =>
            {
                ListViewItem row;
                if (!usbRows.TryGetValue(serial, out row))
                {
                    row = new ListViewItem(serial);
                    row.SubItems.Add(status);
                    row.SubItems.Add(detail);
                    row.Tag = logPath ?? "";
                    usbRows[serial] = row;
                    lvUsb.Items.Add(row);
                }
                else
                {
                    row.SubItems[1].Text = status;
                    row.SubItems[2].Text = detail;
                    if (!string.IsNullOrEmpty(logPath)) row.Tag = logPath;
                }
                row.BackColor = status == "READY"
                    ? Color.FromArgb(6, 78, 59)
                    : (status == "ERROR" ? Color.FromArgb(127, 29, 29) : Color.FromArgb(30, 58, 138));
                RefreshStats();
            }));
        }

        private void RefreshStats()
        {
            if (IsDisposed || !IsHandleCreated) return;
            int btTotal = lvBt.Items.Count;
            int btSent = 0;
            foreach (var v in btSentState.Values) if (v.StartsWith("נשלח")) btSent++;
            int usbTotal = lvUsb.Items.Count;
            lblStats.Text = string.Format("טלפונים: {0} | נשלחו: {1} | USB: {2}", btTotal, btSent, usbTotal);
        }

        private void AppendLog(string msg)
        {
            if (IsDisposed) return;
            string line = "[" + DateTime.Now.ToString("HH:mm:ss") + "] " + msg + Environment.NewLine;
            if (!IsHandleCreated || !InvokeRequired)
            {
                txtLog.AppendText(line);
                return;
            }
            BeginInvoke(new Action(() => txtLog.AppendText(line)));
        }

        private void StopAllBackground()
        {
            btAutoRunning = false;
            if (btCts != null) btCts.Cancel();
            if (usbProc != null && !usbProc.HasExited)
            {
                try { usbProc.Kill(); } catch { }
            }
        }
    }
}
