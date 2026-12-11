# MyShop 供货接口对接指南

MyShop 开放供货接口兼容卡易信 3.0 协议。

## 快速接入

1. 在采购系统新增供货商，接口类型选择 **卡易信 3.0**。
2. 基础地址填 **`https://mc.mc520.top`**。会自动拼接接口路径的系统只需填写域名。自行开发时，完整接口路径以 `/api/v3/` 开头。
3. 管理员开通权限后，进入 MyShop **个人中心 → 开放供货接口**，查看 **App ID** 并生成自己的 **App Secret**。密钥明文只显示一次，请保存后填写到采购系统。如有 IP 白名单限制，请使用已允许的出口 IP。
4. 先测试账户查询或同步商品，再下单。订单使用该商户账户的余额结算。

账户查询地址为 `POST https://mc.mc520.top/api/v3/user/getAccount`。成功时返回 `{"code":1000,"msg":"success","data":{"balance":100.00}}`，金额单位为人民币元。

## 请求与签名

所有接口均使用 `POST`。有 JSON 请求体时使用 UTF-8 和 `Content-Type: application/json`。请求包含以下四个头字段。

| 请求头 | 值 |
| --- | --- |
| `X-App-Id` | MyShop 提供的 App ID |
| `X-Version` | 固定为 `3.0` |
| `X-Timestamp` | 10 位 Unix 秒时间戳，允许与服务端相差 300 秒 |
| `X-Signature` | 签名的 32 位 MD5 十六进制字符串 |

先把 `appId + appSecret + "3.0" + timestamp` 无分隔符拼接为 UTF-8 字节，再追加实际发送的原始请求体字节，对结果计算 MD5。账户和分类查询可以发送零字节请求体，此时只签名头字段对应的字符串。若发送 `{}`，这两个字符同样参与签名。

```python
import hashlib
import json
import os
import time
from urllib.request import Request, urlopen

app_id = os.environ["MYSHOP_APP_ID"]
secret = os.environ["MYSHOP_APP_SECRET"]
version = "3.0"
timestamp = str(int(time.time()))
body = b""
prefix = (app_id + secret + version + timestamp).encode("utf-8")
signature = hashlib.md5(prefix + body).hexdigest()

request = Request(
    "https://mc.mc520.top/api/v3/user/getAccount",
    data=body,
    method="POST",
    headers={
        "Content-Type": "application/json",
        "X-App-Id": app_id,
        "X-Version": version,
        "X-Timestamp": timestamp,
        "X-Signature": signature,
    },
)
with urlopen(request, timeout=15) as response:
    result = json.load(response)
if result["code"] != 1000:
    raise RuntimeError(result["msg"])
print(result["data"]["balance"])
```

以响应 JSON 的 `code` 判断成功。业务及鉴权错误通常为 HTTP 200、`code=1001`，原因见 `msg`。限流和维护可分别返回 HTTP 429、503。下单结果不明确时，按同一个 `outerNumber` 查单或重试。

## 接口速查

下表所有路径均以 `/api/v3` 开头。成功响应的数据均在 `data` 下。

| 路径 | 请求参数与返回 |
| --- | --- |
| `/user/getAccount` | 可省略请求体，返回 `balance`。 |
| `/goods/getDirs` | 可省略请求体，返回分类数组，子分类在 `children`。 |
| `/goods/getList` | `page` 从 1 开始，每页 50 条。可按 `goodsType`、`skuType`、`keyWord`、`dirId` 筛选，`showDirId=1` 时返回商品的 `dirIds`。返回 `allCount`、`allPage`、`items`。 |
| `/goods/getDetail` | 传列表返回的 `goodsId`，获取价格、库存、规格、购买数量限制和充值模板。 |
| `/order/create` | 必填 `goodsId`、`count`、`outerNumber`。按商品传 `sku`、`attach`，可选 `safePrice`、`notifyUrl`。返回 `orderNumber` 和 `cards`。 |
| `/order/getDetail` | 传 `orderNumber` 或 `outerNumber`，返回订单状态、数量、金额 `money`、已退金额 `retMoney`、结果和卡券。 |
| `/order/refunds` | 传 `orderNumber` 或 `outerNumber`，已在售后或已退款时返回 `status`。新售后申请走 `/complaint/create`。 |
| `/complaint/create` | 传 `orderNumber`、`content`，首次需传 `topic`。可选 `notifyUrl`、`base64Image`，成功返回 `reqId`。 |
| `/card/getDetail` | 传订单返回的 `cardId` 查询本商户卡券。 |

站内转账 `/user/transfer`、作废卡券 `/card/void`、创建兑换码 `/cdkey/create` 当前不支持。

## 商品与下单

如果采购系统关联货源时只支持填写商品编号，先在 MyShop **个人中心 → 开放供货接口**打开「按规格拆分供货」，再在采购系统重新拉取商品。多规格商品的可见规格会分别出现在列表中，每款都有自己的 `goodsId`。查询详情和下单时使用该编号，`sku` 可以省略。商品和规格仍在原商品里维护，库存跟随对应规格。

- `goodsType=1` 为卡券，`3` 为直充。单规格商品的价格和库存见 `salesPrice`、`stockCount`。多规格商品使用 `goodsSku.details`，读取 `sku`、`money`、`count`、`status`，下单时传选中的 `sku` 字符串。
- `multiple` 表示每个购买单位对应的发货单位数。展示单价按发货单位计，`count` 按购买单位传，库存亦按发货单位返回。结算以订单的 `money` 为准。
- 商品有 `rechargeTemplates` 时，按模板将 `title` 填进 `attach[].name`，把用户输入作为字符串填进 `attach[].value`。
- 为每笔采购分配唯一 `outerNumber`，最长 100 字符。网络超时后保持原采购单号和订单参数，同一请求不会重复扣款。修改参数后不能复用原采购单号。
- `safePrice` 是整笔订单金额上限，单位为元。省略或传 `0` 时不设上限。价格可能变化，下单前可先刷新商品详情。

下面是单规格卡券的请求示例，请用实际商品 ID、采购单号及接收地址替换示例值。

```json
{
  "goodsId": 10001,
  "count": 1,
  "outerNumber": "BUYER-20261211-0001",
  "safePrice": 12.50,
  "notifyUrl": "https://buyer.example/myshop/order"
}
```

下单返回空 `cards` 时，发货结果可通过订单回调或查单获取。卡券字段为 `cardId`、`cardNo`、`cardPwd`、`status`、`cancelRequest` 和 `result`。本接口的 `cancelRequest` 为 `0`。订单状态如下。

| `status` | 含义 |
| --- | --- |
| 0 | 待付款 |
| 1 | 已付款，待处理 |
| 2 | 处理中 |
| 3 | 已发货 |
| 4 | 已过期 |
| 5 | 已退款 |
| 8 | 发货前售后处理中 |
| 9 | 发货后售后处理中 |

## 售后与回调

首条申诉内容使用 `topic`（最多 50 字符）和 `content`（最多 500 字符）。`base64Image` 最多 5 张，解码后合计不超过 10 MiB，每张传原始 Base64 字符串。内容原样重试会返回同一个 `reqId`。待处理期间可补充证据，补充请求可获得新的 `reqId`，回调地址沿用首次提交的值。

下单时的 `notifyUrl` 接收订单通知，首次申诉时的 `notifyUrl` 接收售后通知。地址须可从公网访问，使用 HTTPS 443 或 HTTP 80，并直接接收请求。MyShop 使用相同的四个头字段签名回调，接收方应当用当前商户密钥对原始请求体验签。回调 JSON 无 `code`、`msg`、`data` 包装。

- **订单回调**与查单字段一致，其中 `cards` 是加密字符串。先 Base64 解码，再用 AES-256-ECB、PKCS#7（Java 使用 `PKCS5Padding`）解密，得到 UTF-8 JSON 卡券数组。直接使用 32 个 ASCII 字符的 App Secret 作为密钥，无需十六进制解码或 IV。
- **售后回调**包含 `reqId`、`orderNumber`、`outerNumber`、`status`、`replay`、`base64Image`。售后状态 `1` 为待处理、`2` 为已回复、`3` 为退款完成、`4` 为已驳回。同一申诉可能收到多次状态更新。
- 持久化处理成功后返回 HTTP 200，响应体为纯文本 `ok`。失败会退避重试，最多尝试 8 次。回调可能重复，同一个订单或申诉也可能产生不同状态的通知。验签后应幂等更新状态，订单可用查单接口核实。
