id: LIVE-CONCURRENCY-001
cause: APPLICATION_ERROR
title: 并发更新冲突，出现超卖或更新丢失
match: OptimisticLockingFailureException, OptimisticLockException, StaleObjectStateException

多个请求同时修改同一行：先查再改，中间被别人改过，结果库存变成负数、余额对不上；用了乐观锁时，则是大量更新失败。平时不明显，促销和高并发时才出现。

## 排查
1. 查出错的是不是同一个商品或账户，热点越集中冲突越多。
2. 看代码是不是先 select 再 update，把计算放在应用里，而不是放在 SQL 里。
3. 看乐观锁失败后怎么处理：直接报错，还是有限次数地重试。

## 处理建议
- 库存这类数据用一条 SQL 完成判断和扣减：update … set stock = stock - 1 where id = ? and stock >= 1，再看影响行数。
- 冲突不多用乐观锁加两三次重试，冲突很多用悲观锁或排队。
- 秒杀这类热点先在 Redis 里预扣，再异步写库，并定期对账。
