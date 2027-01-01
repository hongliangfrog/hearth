---
name: diary-actions
description: 日记，下一步，待办，想做，打算，计划做
version: 1
---
# 日记里的下一步
目的：主人在日记里写的"想做的事"，别让它只停在日记里。
做法：
1. 晚间复盘时程序会从当天日记里找出"明天要…、记得…、打算…"的句子，记成待办。
2. 主人问"我日记里有什么没做"，matter_list 里看 kind=diary 的事项。
3. 主人说做了，matter_update done；说不做了，status=dismissed。
4. 一次最多提醒主人 1 件，别一股脑列出来。
