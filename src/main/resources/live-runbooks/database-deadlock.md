id: LIVE-DEADLOCK-001
cause: APPLICATION_ERROR
title: 数据库死锁，事务被回滚
match: Deadlock found when trying to get lock, DeadlockLoserDataAccessException, deadlock detected

两个事务各自占着一行，又在等对方那一行，数据库会选一个回滚，对应的请求报错。通常偶发，并发越高越频繁。常见原因是两段代码按不同的顺序更新同样的几行，或更新条件没有索引、锁住了很多行。

## 排查
1. MySQL 执行 SHOW ENGINE INNODB STATUS，看 LATEST DETECTED DEADLOCK 里两个事务各执行到哪条语句、在等哪个索引。
2. 对照代码，找出这两条语句所在的事务，比较它们更新各行的顺序。
3. 对更新语句看执行计划，确认条件用到了索引。

## 处理建议
- 所有事务按同样的顺序更新，例如批量更新前先按主键排序。
- 事务尽量短，不要在事务里调用外部接口。
- 被回滚的事务可以整体重试一两次，重试前确认事务里没有发消息、调接口这类无法回滚的操作。
