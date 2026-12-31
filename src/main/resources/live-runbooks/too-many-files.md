id: LIVE-FD-001
cause: APPLICATION_ERROR
title: 文件句柄用完，打不开文件和连接
match: Too many open files

报 Too many open files，新的网络连接和文件都打不开，接口大面积失败。每个文件、每条网络连接都占用一个句柄，打开之后没有关闭就会越积越多。

## 排查
1. 对比 ls /proc/<pid>/fd | wc -l 和 ulimit -n，确认已经接近上限。
2. 用 lsof -p <pid> 按类型统计：大量 CLOSE_WAIT 的连接，说明对方已经断开，自己没有关闭；大量同一目录的文件，说明读完没有关闭。
3. 在代码里搜索没有用 try-with-resources 的 InputStream、HTTP 响应和 Files.list。

## 处理建议
- 先重启恢复，再修复没有关闭的地方。
- 上限本身太小（例如 1024）时，调大到 65535。
- 把句柄使用率加入监控，超过七成时告警。
