import { createSocket } from 'node:dgram';

/**
 * 发送网络唤醒（Wake-on-LAN）魔术包：6 字节 0xFF + 16 次目标 MAC。
 * 需要目标电脑在 BIOS/网卡中开启 WOL，且与 Hearth 主机在同一局域网。
 */
export function sendMagicPacket(
  mac: string,
  broadcast = '255.255.255.255',
  port = 9,
): Promise<void> {
  const bytes = Buffer.from(mac.replace(/[:-]/g, ''), 'hex');
  if (bytes.length !== 6) return Promise.reject(new Error(`无效的 MAC 地址：${mac}`));
  const packet = Buffer.alloc(6 + 16 * 6, 0xff);
  for (let i = 0; i < 16; i++) bytes.copy(packet, 6 + i * 6);

  return new Promise((resolve, reject) => {
    const socket = createSocket('udp4');
    socket.once('error', (err) => {
      socket.close();
      reject(err);
    });
    socket.bind(() => {
      socket.setBroadcast(true);
      socket.send(packet, port, broadcast, (err) => {
        socket.close();
        if (err) reject(err);
        else resolve();
      });
    });
  });
}
