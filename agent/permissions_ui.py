"""Local-only AnyToss grant editor. Never exposed as an MCP tool."""
import json
import os
from pathlib import Path
import tempfile
import time
import tkinter as tk
from tkinter import filedialog, messagebox, simpledialog, ttk


def configure(path, api):
    root = tk.Tk()
    root.title("随传 · Agent 授权")
    root.minsize(660, 425)
    box = ttk.Frame(root, padding=18)
    box.pack(fill="both", expand=True)
    status = tk.StringVar()
    ttk.Label(box, textvariable=status, font=("Microsoft YaHei UI", 12, "bold")).pack(anchor="w")
    ttk.Label(box, text="只给可信的本地客户端授权。修改将在保存后生效，撤销全部立即生效。").pack(anchor="w", pady=(4, 12))
    table = ttk.Treeview(box, columns=("group", "alias", "detail"), show="headings", height=11)
    for name, label, width in (("group", "范围", 70), ("alias", "名称", 120), ("detail", "授权内容", 440)):
        table.heading(name, text=label)
        table.column(name, width=width)
    table.pack(fill="both", expand=True)
    labels = dict(folders="文件夹", devices="收件人", pull_devices="可拉取设备", tests="测试机")
    mapping = {}
    before = path.read_bytes() if path.exists() else b""
    try:
        policy = json.loads(before) if before else {}
        assert isinstance(policy, dict) and all(isinstance(policy.get(k, {}), dict) for k in labels)
    except (ValueError, AssertionError):
        messagebox.showerror("无法载入", "配置无效，已停止编辑。请检查 " + str(path))
        root.destroy()
        return
    for key in labels:
        policy.setdefault(key, {})

    def refresh():
        table.delete(*table.get_children())
        mapping.clear()
        active = policy.get("enabled") and policy.get("expires", 0) > time.time()
        status.set("授权至 " + time.strftime("%Y-%m-%d %H:%M", time.localtime(policy["expires"])) if active else "授权未启用或已过期")
        for section, label in labels.items():
            for name, value in policy[section].items():
                if section == "tests":
                    value = f"{value['serial']}  ·  {value['package']}  ·  {', '.join(value['actions'])}"
                row = table.insert("", "end", values=(label, name, value))
                mapping[row] = section, name

    def add(section, value):
        name = simpledialog.askstring("指定名称", "给 Agent 使用的名称（不含路径或特殊符号）")
        if name is None:
            return
        if not api.match(api.ALIAS, name) or not name.strip():
            messagebox.showerror("名称无效", "请使用 1 至 48 位字母、数字、中文、空格、点、横线或下划线。")
            return
        if name in policy[section] and not messagebox.askyesno("替换授权", "替换已有的同名条目？"):
            return
        policy[section][name] = value
        refresh()

    def directory():
        value = filedialog.askdirectory(title="请选择仅存放可发送文件的目录")
        if not value:
            return
        folder = Path(value).resolve()
        if folder == folder.parent or folder == path.parent.parent or folder.is_relative_to(path.parent):
            messagebox.showerror("不可用", "请选择专用的文件目录。")
            return
        if messagebox.askyesno("允许读取并发送", f"允许 Agent 列出并向已授权收件人发送以下文件夹顶层的普通文件？\n\n{folder}"):
            add("folders", str(folder))

    def device():
        records = api.pairs(path.parent.parent / "pairs.json")
        available = []
        for pin, entry in records.items():
            try:
                host = api.peer_address(records, pin)
                available.append((pin, entry.get("label", ""), host))
            except api.Denied:
                pass
        if not available:
            messagebox.showinfo("未发现配对", "请先在随传客户端配对一台局域网设备。")
            return
        prompt = "\n".join(f"{i+1}. {label} · {host} · {pin[:16]}" for i, (pin, label, host) in enumerate(available))
        i = simpledialog.askinteger("添加收件人", prompt + "\n\n输入允许接收授权文件的设备序号", minvalue=1, maxvalue=len(available))
        if i:
            add("devices", available[i-1][0])

    def pull_device():
        records = api.pairs(path.parent.parent / "pairs.json")
        available = []
        for pin, entry in records.items():
            try:
                host = api.peer_address(records, pin)
                available.append((pin, entry.get("label", ""), host))
            except api.Denied:
                pass
        if not available:
            messagebox.showinfo("未发现配对", "请先在随传客户端配对一台局域网设备。")
            return
        prompt = "\n".join(f"{i+1}. {label} · {host} · {pin[:16]}" for i, (pin, label, host) in enumerate(available))
        i = simpledialog.askinteger("添加可拉取设备", prompt + "\n\n输入允许 Agent 从其共享目录拉取文件的设备序号", minvalue=1, maxvalue=len(available))
        if i:
            add("pull_devices", available[i-1][0])

    def lab():
        serial = simpledialog.askstring("测试机", "输入已由你授权调试的专用测试机序列号。\n本步骤只保存授权，不连接设备。")
        if not serial:
            return
        if not api.match(api.SERIAL, serial):
            messagebox.showerror("无效序列号", "请检查序列号。")
            return
        filename = filedialog.askopenfilename(title="选择允许安装的单个 APK", filetypes=[("Android", "*.apk")])
        if not filename:
            return
        apk = Path(filename)
        if apk.parent.resolve() not in [Path(p) for p in policy["folders"].values()]:
            messagebox.showerror("未授权文件夹", "请先添加 APK 所在的文件夹。")
            return
        try:
            with tempfile.TemporaryDirectory() as tmp:
                copy = Path(tmp) / "target.apk"
                digest = api.snapshot(apk, copy, api.safe_stat(apk), lambda: None)
                meta = api.apk_info(copy)
        except Exception as exc:
            messagebox.showerror("无法验证 APK", api.reason(exc) + "\n请检查 Android SDK 和 APK 签名。")
            return
        summary = (f"测试机  {serial}\n应用  {meta['package']}  ·  {meta['version']}\n\n"
                   f"证书 SHA-256\n{meta['certificate']}\n\n文件 SHA-256\n{digest}\n\n"
                   "保存后，Agent 可以在授权时段安装或覆盖安装这个 APK。确认仅在专用测试机上使用？")
        if not messagebox.askyesno("核对安装授权", summary, default="no"):
            return
        actions, marker = ["install"], ""
        if meta["activity"] and messagebox.askyesno("启动", "允许安装后启动并检查应用是否在前台？", default="no"):
            actions.append("launch")
            marker = simpledialog.askstring("首页校验", "输入首页独有的可见文本、控件 ID 或内容描述。\n留空跳过该权限。") or ""
            if marker.strip():
                actions.append("home")
            if messagebox.askyesno("截图", "允许保存整屏截图到本机？截图可能包含通知等隐私内容。", default="no"):
                actions.append("screenshot")
            if messagebox.askyesno("日志", "允许保存应用进程的最近日志到本机？日志可能包含敏感信息。", default="no"):
                actions.append("logs")
            if messagebox.askyesno("受控交互", "允许在测试应用处于前台时执行受控点击、滑动和按键？", default="no"):
                actions.append("ui_act")
        add("tests", dict(serial=serial, sha256=digest, certificate=meta["certificate"],
                          package=meta["package"], marker=marker, actions=actions))

    def remove():
        for row in table.selection():
            section, name = mapping[row]
            policy[section].pop(name)
        refresh()

    def save(revoke=False):
        nonlocal before, policy
        if revoke:
            policy = dict(enabled=False, expires=0, folders={}, devices={}, pull_devices={}, tests={})
        else:
            if not any(policy[k] for k in labels):
                save(True)
                return
            if (path.read_bytes() if path.exists() else b"") != before:
                messagebox.showerror("配置已变化", "为避免恢复已撤销的权限，请重新打开本窗口。")
                return
            hours = simpledialog.askinteger("保存并启用", "为列表中的全部项目授权多少小时？", initialvalue=1, minvalue=1, maxvalue=168)
            if not hours:
                return
            policy.update(enabled=True, expires=int(time.time()) + 3600 * hours)
        policy["revision"] = api.token()
        path.parent.mkdir(parents=True, exist_ok=True)
        encoded = json.dumps(policy, ensure_ascii=False, indent=2).encode("utf-8")
        with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
            tmp.write(encoded)
        os.replace(tmp.name, path)
        before = encoded
        refresh()
        api.audit(path.parent, "revoke_all" if revoke else "policy_saved", expires=policy["expires"],
                  grants={k: list(policy[k]) for k in labels})

    first = ttk.Frame(box)
    first.pack(fill="x", pady=10)
    for text, fn in (("添加文件夹", directory), ("添加收件人", device), ("添加拉取设备", pull_device), ("添加测试机", lab), ("移除选中", remove)):
        ttk.Button(first, text=text, command=fn).pack(side="left", padx=(0, 6))
    ttk.Label(box, text=str(path), foreground="#555555").pack(anchor="w")
    ttk.Button(box, text="撤销全部", command=lambda: save(True)).pack(side="left", pady=(12, 0))
    ttk.Button(box, text="保存并限时授权", command=save).pack(side="right", pady=(12, 0))
    refresh()
    root.mainloop()
