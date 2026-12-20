# GlassTalk（Rokid 眼鏡 AIUI 版）

直接跑在 Rokid Glasses 上的語音對話智能體：說話 → 鏡片顯示回答 → 朗讀。

## 安裝到眼鏡

1. 用和 Hi Rokid App 相同的帳號登入 [AIUI Studio Global](https://aiui-global.rokid.com/)。
2. New Agent → Import from GitHub，貼上
   `https://github.com/ciaoannann/test1/tree/glasstalk-aiui`
3. （要用 Claude 才需要）Code 頁籤打開 `config.js`，把 Claude API 金鑰貼進引號裡。
4. Build & Review → 打包 AIX → 儲存。
5. 手機 Hi Rokid App：設定 → Developer Options → AIUI → Update glasses resource。
6. 對眼鏡說「Hi Rokid, open GlassTalk」。

## 語音指令

快速模式／標準模式／最強模式、內建模式／Claude 模式、清除對話、查看用量、停止、暫停聆聽、結束對話。

按一下鏡腿：回答中是打斷，其他時候是暫停或繼續聆聽。
