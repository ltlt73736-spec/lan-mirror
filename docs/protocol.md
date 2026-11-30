# 传输协议

核心原则：视频和控制分离、坐标归一化、视频帧长度前缀、控制消息定长二进制。

## 端口

| 端口 | 协议 | 用途 |
|---|---|---|
| 27183 | 裸 TCP | 只推视频，给 ffplay / 原生客户端调试用 |
| 27184 | WebSocket | `/info` `/video` `/control` 三个路径 |

## 视频帧格式（裸 TCP 与 /video 共用）

```
+--------+--------+------------------+
| 4B len | 1B flag|  payload (len)   |
+--------+--------+------------------+
  大端     见下表     H.264 AVCC 数据
```

`len` 是 payload 长度，不含 5 字节头。

| flag | 含义 |
|---|---|
| 0x00 | 配置帧（SPS + PPS） |
| 0x01 | 关键帧（IDR） |
| 0x02 | 普通帧（P/B） |

### 为什么 payload 是 AVCC 而不是 Annex-B

MediaCodec 输出的是 Annex-B（NAL 之间用 `00 00 00 01` 分隔），但 **WebCodecs 的
`VideoDecoder.decode()` 只接受 AVCC**（每个 NAL 前加 4 字节大端长度），且配置帧要单独
放进 `configure({ description })`。

所以 `Protocol.kt` 里要做一次转换：

```
输入 Annex-B:  00 00 00 01 [SPS] 00 00 00 01 [PPS] 00 00 00 01 [slice]
输出 AVCC:     [4B len][SPS] [4B len][PPS] [4B len][slice]
```

这个转换不能省，省了浏览器端会直接报 `EncodingError`。

### 保活：/video 上每 2 秒一个 WS ping

H.264 只在画面**有变化**时才出帧。手机切到后台、屏幕静止时，这条连接可能几十秒
一个字节都不走，于是 Wi-Fi 省电、路由器会话表、厂商的后台网络策略都可能把「空闲连接」
回收掉——表现就是「用着用着掉线」。

所以服务端在 `/video` 上每 2 秒发一个零长度 WS ping（`0x89 0x00`）。客户端协议栈自动
回 pong，应用层看不到它，唯一作用是让连接上一直有零星字节。客户端可以据此做存活判断
（桌面端：6 秒收不到任何字节就主动断开重连）。裸 TCP 端口 27183 不发保活。

## /info 握手

`GET /info`（WebSocket 升级前用普通 HTTP GET 也行，升级后服务端主动推一条 JSON）：

```json
{
  "device": "HUAWEI Mate 60",
  "width": 1260,
  "height": 2720,
  "density": 480,
  "version": 1
}
```

客户端拿到原始分辨率后，用来把窗口坐标换算成归一化坐标。

## /control 控制消息

客户端 → 服务端，**全部二进制**，首字节是类型。

### 坐标统一归一化到 u16（0..65535）

不传像素是因为窗口大小和手机分辨率不一致，客户端自己缩放会引入误差；服务端拿到
`0..65535` 后乘 `width/65535` 还原，和分辨率解耦。

| type | 名称 | 载荷 | 总长 |
|---|---|---|---|
| 0x01 | MOVE | `u16 x, u16 y` | 5 |
| 0x02 | DOWN | `u8 button, u16 x, u16 y` | 6 |
| 0x03 | UP | `u8 button, u16 x, u16 y` | 6 |
| 0x04 | SCROLL | `i8 dir, u16 x, u16 y` | 6 |
| 0x05 | KEY | `u32 keycode, u8 action` | 6 |
| 0x06 | BACK | 空 | 1 |
| 0x07 | HOME | 空 | 1 |
| 0x08 | RECENTS | 空 | 1 |
| 0x09 | CLIPBOARD | UTF-8 文本 | 1+n |

`button`：0 左键、1 中键、2 右键（右键映射为系统返回）。
`dir`：+1 向上滚（内容上移）、-1 向下滚。
`action`：0 抬起、1 按下。

### 为什么不用 JSON

一次点击 JSON 约 60~70 字节，定长二进制 6 字节。鼠标移动每秒几百次，差距是十倍级的
带宽和解析开销。参考 scrcpy 的 `control_msg.c`，思路一致。

## 关键：客户端必须做事件合并

`dispatchGesture` 有 20~50ms 的固定延迟，且连续调用会互相打断。所以客户端侧要：

- `MOVE` 最多 60 次/秒，用 rAF 节流，只发最后一个位置
- 同位置的重复 `MOVE` 直接丢弃
- 按住不动时**不要**持续发 DOWN

## 服务端注入路径

```
web 鼠标事件
  → /control MOVE|DOWN|UP (归一化坐标)
    → RemoteInputService
      → GestureDescription(StrokeDescription(path, startTime, duration))
        → dispatchGesture()
```

单击 = `path` 只有一个点、`duration = 60ms`
长按 = 同点、`duration` 按按住时长
滑动 = `path` 至少两个点、`duration ≤ 300ms`（超过会被系统判定为长按拖拽）

## 版本演进

`version: 1`。加字段时只增不改、客户端按 type 跳过未知类型，保证老客户端不崩。
