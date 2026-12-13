using System.Buffers.Binary;
using System.ComponentModel;
using System.Diagnostics;
using System.Net;
using System.Runtime.InteropServices;
using System.Xml.Linq;
using System.Xml.XPath;
using GlassVpn.Core;

namespace GlassVpn.Service;

/// <summary>Non-persistent WFP filters, explicitly deleted on stop and at service recovery.
/// BFE removes them on restart or reboot; nothing is persisted in Windows Firewall.</summary>
sealed partial class Barrier : IDisposable
{
    static readonly Guid ConnectV4 = new("c38d57d1-05a7-4c33-904f-7fbceee60e82");
    static readonly Guid ConnectV6 = new("4a72393b-319f-44bc-84c3-ba54dcb3b6b4");
    static readonly Guid AppId = new("d78e1e87-8644-4ea5-9437-d809ecefc971");
    static readonly Guid LocalInterface = new("667fd755-d695-434a-8af5-d3835a1259bc");
    static readonly Guid RemoteAddress = new("b235ae9a-1d64-49b8-a44c-5ff3d9095045");
    const uint Permit = 0x1002, Block = 0x1001, Uint64 = 4, ByteBlob = 12, V4AddrMask = 0x100, V6AddrMask = 0x101;
    nint engine;
    readonly Dictionary<nint, List<nint>> nativeStrings = new();

    public bool Active => engine != 0;

    public void Start(Net.Physical? physical) => Apply(physical);

    public void Update(Net.Physical? physical)
    {
        if (Active)
            Apply(physical);
    }

    void Apply(Net.Physical? physical)
    {
        var next = OpenSession();
        try
        {
            Check(FwpmTransactionBegin0(next, 0));
            foreach (var layer in new[] { ConnectV4, ConnectV6 })
            {
                AddAppPermit(next, layer, Paths.Xray);
                AddAppPermit(next, layer, Paths.SingBox);
                AddAppPermit(next, layer, Environment.ProcessPath!);
            }
            foreach (var (network, prefix) in new[]
                     {
                         ("10.0.0.0", 8), ("172.16.0.0", 12), ("192.168.0.0", 16),
                         ("169.254.0.0", 16), ("100.64.0.0", 10), ("224.0.0.0", 24),
                     })
                AddPrivatePermitV4(next, network, prefix);
            AddPrivatePermitV6(next, "fe80::", 10);
            AddPrivatePermitV6(next, "ff02::", 16);
            AddBlock(next, ConnectV4, physical);
            AddBlock(next, ConnectV6, physical);
            Check(FwpmTransactionCommit0(next));
        }
        catch
        {
            CloseEngine(next);
            throw;
        }
        var previous = engine;
        engine = next;
        if (previous != 0)
            CloseEngine(previous);
        Log.Write("wfp: dynamic session filters active");
    }

    public void Stop()
    {
        var previous = engine;
        engine = 0;
        if (previous != 0)
        {
            CloseEngine(previous);
            Log.Write("wfp: dynamic session filters removed");
        }
    }

    public void Dispose() => Stop();

    public void CleanupStale()
    {
        var path = Path.GetTempFileName();
        try
        {
            var psi = new ProcessStartInfo("netsh", $"wfp show filters file=\"{path}\"")
            {
                UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardOutput = true, RedirectStandardError = true,
            };
            using var process = Process.Start(psi)!;
            if (!process.WaitForExit(20_000))
            {
                process.Kill();
                throw new TimeoutException("netsh wfp show filters");
            }
            if (process.ExitCode != 0)
                throw new InvalidOperationException("netsh wfp show filters failed");
            var doc = XDocument.Load(path);
            var keys = doc.XPathSelectElements(
                    "//*[local-name()='item'][*[local-name()='displayData']/*[local-name()='name']='Glass VPN runtime']/*[local-name()='filterKey']")
                .Select(node => Guid.Parse(node.Value)).ToArray();
            if (keys.Length == 0)
                return;
            Check(FwpmEngineOpen0(null, 10, 0, 0, out var handle));
            try
            {
                for (var i = 0; i < keys.Length; i++)
                {
                    var key = keys[i];
                    Check(FwpmFilterDeleteByKey0(handle, ref key));
                }
            }
            finally
            {
                FwpmEngineClose0(handle);
            }
            Log.Write($"wfp: removed {keys.Length} filters left by a previous process");
        }
        finally
        {
            File.Delete(path);
        }
    }

    nint OpenSession()
    {
        Check(FwpmEngineOpen0(null, 10, 0, 0, out var handle));
        if (handle == 0)
            throw new InvalidOperationException("WFP returned a null engine handle");
        nativeStrings[handle] = [];
        return handle;
    }

    void CloseEngine(nint handle)
    {
        CleanupStale();
        FwpmEngineClose0(handle);
        if (!nativeStrings.Remove(handle, out var strings))
            return;
        foreach (var ptr in strings)
            Marshal.FreeHGlobal(ptr);
    }

    void AddAppPermit(nint handle, Guid layer, string path)
    {
        Check(FwpmGetAppIdFromFileName0(path, out var blob));
        try
        {
            Add(handle, layer, Permit, 0x400, [Condition(AppId, ByteBlob, blob)]);
        }
        finally
        {
            FwpmFreeMemory0(ref blob);
        }
    }

    void AddPrivatePermitV4(nint handle, string network, int prefix)
    {
        var value = new FWP_V4_ADDR_MASK
        {
            addr = BinaryPrimitives.ReadUInt32BigEndian(IPAddress.Parse(network).GetAddressBytes()),
            mask = uint.MaxValue << (32 - prefix),
        };
        var ptr = Marshal.AllocHGlobal(Marshal.SizeOf(value));
        try
        {
            Marshal.StructureToPtr(value, ptr, false);
            Add(handle, ConnectV4, Permit, 0x300, [Condition(RemoteAddress, V4AddrMask, ptr)]);
        }
        finally
        {
            Marshal.FreeHGlobal(ptr);
        }
    }

    void AddPrivatePermitV6(nint handle, string network, int prefix)
    {
        var value = new FWP_V6_ADDR_MASK { address = IPAddress.Parse(network).GetAddressBytes(), prefix = (byte)prefix };
        var ptr = Marshal.AllocHGlobal(Marshal.SizeOf(value));
        try
        {
            Marshal.StructureToPtr(value, ptr, false);
            Add(handle, ConnectV6, Permit, 0x300, [Condition(RemoteAddress, V6AddrMask, ptr)]);
        }
        finally
        {
            Marshal.FreeHGlobal(ptr);
        }
    }

    void AddBlock(nint handle, Guid layer, Net.Physical? physical)
    {
        FWPM_FILTER_CONDITION0[] conditions = physical is null
            ? []
            : new[] { Condition(LocalInterface, 3, physical.Index) };
        Add(handle, layer, Block, 0x100, conditions);
    }

    static FWPM_FILTER_CONDITION0 Condition(Guid key, uint type, nint value) => new()
    {
        fieldKey = key, matchType = 0, conditionValue = new FWP_VALUE0 { type = type, value = value },
    };

    void Add(nint handle, Guid layer, uint action, ulong weight, FWPM_FILTER_CONDITION0[] conditions)
    {
        var name = Marshal.StringToHGlobalUni("Glass VPN runtime");
        var conditionPtr = conditions.Length == 0 ? 0 : Marshal.AllocHGlobal(Marshal.SizeOf<FWPM_FILTER_CONDITION0>() * conditions.Length);
        nativeStrings[handle].Add(name);
        try
        {
            for (var i = 0; i < conditions.Length; i++)
                Marshal.StructureToPtr(conditions[i], conditionPtr + i * Marshal.SizeOf<FWPM_FILTER_CONDITION0>(), false);
            var filter = new FWPM_FILTER0
            {
                filterKey = Guid.Empty, layerKey = layer, subLayerKey = Guid.Empty,
                displayData = new FWPM_DISPLAY_DATA0 { name = name },
                weight = new FWP_VALUE0 { type = 0, value = 0 },
                numFilterConditions = (uint)conditions.Length, filterCondition = conditionPtr,
                action = new FWPM_ACTION0 { actionType = action },
            };
            var filterPtr = Marshal.AllocHGlobal(Marshal.SizeOf<FWPM_FILTER0>());
            try
            {
                var bytes = new byte[Marshal.SizeOf<FWPM_FILTER0>()];
                Marshal.Copy(bytes, 0, filterPtr, bytes.Length);
                Marshal.StructureToPtr(filter, filterPtr, false);
                Check(FwpmFilterAdd0(handle, filterPtr, 0, out _));
            }
            finally
            {
                Marshal.FreeHGlobal(filterPtr);
            }
        }
        finally
        {
            if (conditionPtr != 0)
                Marshal.FreeHGlobal(conditionPtr);
        }
    }

    static void Check(uint result)
    {
        if (result != 0)
            throw new Win32Exception((int)result);
    }

    [StructLayout(LayoutKind.Sequential)]
    struct FWPM_DISPLAY_DATA0 { public nint name, description; }

    [StructLayout(LayoutKind.Sequential)]
    struct FWP_BYTE_BLOB { public uint size; public nint data; }

    [StructLayout(LayoutKind.Explicit)]
    struct FWP_VALUE0 { [FieldOffset(0)] public uint type; [FieldOffset(8)] public nint value; }

    [StructLayout(LayoutKind.Sequential)]
    struct FWPM_FILTER_CONDITION0 { public Guid fieldKey; public uint matchType; public FWP_VALUE0 conditionValue; }

    [StructLayout(LayoutKind.Sequential)]
    struct FWPM_ACTION0 { public uint actionType; public Guid providerKey; }

    [StructLayout(LayoutKind.Sequential)]
    struct FWPM_FILTER0
    {
        public Guid filterKey;
        public FWPM_DISPLAY_DATA0 displayData;
        public uint flags;
        public nint providerKey;
        public FWP_BYTE_BLOB providerData;
        public Guid layerKey, subLayerKey;
        public FWP_VALUE0 weight;
        public uint numFilterConditions;
        public nint filterCondition;
        public FWPM_ACTION0 action;
        public Guid providerContextKey;
        public nint reserved;
        public ulong filterId;
        public FWP_VALUE0 effectiveWeight;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct FWP_V4_ADDR_MASK { public uint addr, mask; }

    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    struct FWP_V6_ADDR_MASK
    {
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 16)] public byte[] address;
        public byte prefix;
    }

    [DllImport("fwpuclnt.dll", CharSet = CharSet.Unicode)]
    static extern uint FwpmEngineOpen0(string? serverName, uint authnService, nint authInfo,
        nint session, out nint engineHandle);

    [DllImport("fwpuclnt.dll")]
    static extern uint FwpmEngineClose0(nint engineHandle);

    [DllImport("fwpuclnt.dll")]
    static extern uint FwpmFilterAdd0(nint engineHandle, nint filter, nint sd, out ulong filterId);

    [DllImport("fwpuclnt.dll")]
    static extern uint FwpmFilterDeleteByKey0(nint engineHandle, ref Guid filterKey);

    [DllImport("fwpuclnt.dll")]
    static extern uint FwpmTransactionBegin0(nint engineHandle, uint flags);

    [DllImport("fwpuclnt.dll")]
    static extern uint FwpmTransactionCommit0(nint engineHandle);

    [DllImport("fwpuclnt.dll", CharSet = CharSet.Unicode)]
    static extern uint FwpmGetAppIdFromFileName0(string fileName, out nint appId);

    [DllImport("fwpuclnt.dll")]
    static extern void FwpmFreeMemory0(ref nint memory);

}
