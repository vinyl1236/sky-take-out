# 苍穹外卖 sky-take-out

基于 Spring Boot 的外卖点餐系统（实战课程项目），分为**管理端**与**用户端**两套接口，包含菜品/套餐管理、订单全流程、数据统计报表、WebSocket 来单提醒等完整业务。

## 功能模块

**管理端**
- 员工登录、员工管理
- 分类管理、菜品管理、套餐管理（含口味、停售/起售、批量操作）
- 图片上传（阿里云 OSS）
- 订单管理：接单、拒单、派送、完成
- 数据统计：营业额统计、用户统计、订单统计、销量排名 Top10（ECharts 图表数据）
- 工作台：今日运营数据、订单管理、菜品总览、套餐总览

**用户端**
- 微信登录（code2session）、店铺营业状态
- 菜品/套餐浏览、购物车、地址簿
- 下单、微信支付（模拟）、订单查询/取消/再来一单、催单
- 配送范围校验（百度地图骑行距离）

**其他**
- WebSocket：来单语音提醒、客户催单提醒
- 定时任务：超时未支付订单自动取消、派送中订单次日自动完成
- JWT 鉴权、全局异常处理、统一返回结果 `Result<T>`

## 技术栈

| 分类 | 技术 |
| --- | --- |
| 框架 | Spring Boot 2.7.3、Spring MVC、MyBatis |
| 数据库 | MySQL 8、Druid 连接池、PageHelper 分页 |
| 缓存 | Redis |
| 鉴权 | JWT |
| 通信 | WebSocket |
| 三方服务 | 阿里云 OSS、微信小程序登录/支付、百度地图 API |
| 工具 | Lombok、Fastjson、Knife4j(Swagger)、Apache Commons Lang |

## 目录结构

```
sky-take-out
├── sky-common      # 公共模块：常量、工具类、异常、返回结果
├── sky-pojo        # 实体类：entity / dto / vo
├── sky-server      # 业务模块：controller / service / mapper / task / config
└── pom.xml         # 聚合工程
```

## 快速开始

1. **建库**：创建数据库 `sky_take_out`，导入项目 SQL 脚本（含表结构与基础数据）
2. **启动 Redis**：默认 `localhost:6379`
3. **配置密钥**：把 `.env.example` 复制成项目根目录的 `.env`，填入你自己的配置

   ```bash
   cp .env.example .env
   ```

4. **启动**：IDEA 里直接运行 `com.sky.SkyApplication`，或命令行

   ```bash
   mvn -pl sky-server -am spring-boot:run
   ```

5. 访问 `http://localhost:8080`，接口文档 `http://localhost:8080/doc.html`

## 环境变量（.env）

| 变量 | 说明 |
| --- | --- |
| `SKY_DB_HOST` / `SKY_DB_PORT` / `SKY_DB_NAME` / `SKY_DB_USER` / `SKY_DB_PASSWORD` | MySQL 连接 |
| `SKY_REDIS_HOST` / `SKY_REDIS_PORT` / `SKY_REDIS_PASSWORD` / `SKY_REDIS_DATABASE` | Redis 连接 |
| `SKY_OSS_ENDPOINT` / `SKY_OSS_ACCESS_KEY_ID` / `SKY_OSS_ACCESS_KEY_SECRET` / `SKY_OSS_BUCKET_NAME` | 阿里云 OSS 图片上传 |
| `SKY_WECHAT_APPID` / `SKY_WECHAT_SECRET` | 微信小程序登录 |
| `SKY_MAP_AK` | 百度地图服务端 AK（配送范围校验） |

> 配置文件通过 `spring.config.import` 读取项目根目录的 `.env`；`.env` 已被 `.gitignore` 忽略，**不会提交到仓库**。仓库里只保留 `.env.example` 模板，clone 后自行补全即可。

## 说明

- 本项目为学习用途，部分三方服务（微信支付）为模拟实现；
- 数据库口令、OSS Key、微信 Secret、百度 AK 等敏感信息一律放在本地 `.env`，请勿提交。
