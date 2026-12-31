id: LIVE-LOCKWAIT-001
cause: SLOW_DATABASE
title: 等行锁超时，有长事务没有提交
match: Lock wait timeout exceeded

一个事务改了数据迟迟不提交，其他要改同一行的请求只能等，等到超时报错（MySQL 默认 50 秒）。等待期间连接一直被占用，连接池也会跟着排队。

## 排查
1. 查 information_schema.innodb_trx，按 trx_started 排序，最早开始的事务往往就是占着锁的。
2. 查 sys.innodb_lock_waits，可以直接看到谁在等谁，以及对方的连接编号。
3. 根据连接编号找到对应的应用和代码，常见的是事务里调用外部接口、一次更新几十万行，或有人手工执行后忘了提交。

## 处理建议
- 确认影响后，结束占着锁的连接，业务会马上恢复。
- 大批量更新拆成小批，每批单独提交。
- 外部调用移到事务外面。
