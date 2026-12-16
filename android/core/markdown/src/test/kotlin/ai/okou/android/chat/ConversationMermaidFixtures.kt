package ai.okou.android.chat

internal val conversationMermaidExamples =
    mapOf(
        "flowchart" to "flowchart LR\n A[收到回复] --> B{正式回复？} --> C[发送提醒]",
        "sequence" to "sequenceDiagram\n A->>B: 发送提醒\n B-->>A: 收到",
        "state" to
            """
            stateDiagram-v2
                state "待处理" as Pending
                state "已完成" as Done
                [*] --> Pending
                Pending --> Done: 确认订单
                Done --> [*]
            """
                .trimIndent(),
        "class" to
            """
            classDiagram
                class Order["订单"] {
                    +String number
                    +confirm()
                }
                class Receipt["收据"]
                Order --> Receipt : 生成
            """
                .trimIndent(),
        "er" to
            """
            erDiagram
                CUSTOMER["客户"]
                ORDER["订单"] {
                    string id PK "订单号"
                    string status "状态"
                }
                CUSTOMER ||--o{ ORDER : 提交
            """
                .trimIndent(),
        "xy" to
            """
            xychart-beta
                title "每月订单"
                x-axis ["一月", "二月", "三月"]
                y-axis "订单数" 0 --> 10
                bar "已下单" [4, 7, 8]
                line "已完成" [2, 4, 6]
            """
                .trimIndent(),
        "pie" to
            """
            pie showData
                title 订单状态
                "已发货" : 50
                "待处理" : 30
                "待付款" : 20
            """
                .trimIndent(),
        "gantt" to
            """
            gantt
                title 发布计划
                dateFormat YYYY-MM-DD
                section 上线准备
                草拟文案 :done, draft, 2026-12-10, 2d
                核对内容 :active, verify, after draft, 2d
                发布公告 :crit, publish, after verify, 1d
            """
                .trimIndent(),
        "mindmap" to
            """
            mindmap
                root((客户支持))
                    排查问题
                        复现步骤
                    发送回复
            """
                .trimIndent(),
        "timeline" to
            """
            timeline
                title 交付记录
                十二月十日 : 接收需求
                十二月十一日 : 核对内容
                十二月十二日 : 发布公告
            """
                .trimIndent(),
    )
