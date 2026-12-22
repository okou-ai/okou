import { CONTENT_INDUSTRY_ID } from "@okouai/api-contracts/validators/onboarding";
import type { OnboardingIndustry } from "@okouai/api-contracts/contracts/onboarding";
import type { UserLocale } from "@okouai/api-contracts/contracts/user-preferences";
import type { OnboardingCard } from "./onboarding-suggestion-context";

type Scenario =
  Exclude<OnboardingIndustry, "other"> | "tool" | "followUp" | "starter";
type Copy = Record<Scenario, string> & {
  rationale: string;
  label: string;
  instruction: string;
};

// Presets are deliberately independent of the editable first-task prompts.
// They ask for input instead of implying a tool has already been read.
const copy = {
  "en-US": {
    [CONTENT_INDUSTRY_ID]: "Turn one customer question into three social posts",
    design: "Make a checklist for reviewing a design before handoff",
    consulting: "Draft five questions for a first client call",
    coaching: "Write a short reflection exercise for after a session",
    finance: "Create a checklist for finding duplicate expenses",
    operations: "Draft a handover template for a recurring task",
    sales: "Draft a follow-up for a prospect who stopped replying",
    software: "Turn a bug report into a reproducible test case",
    research: "Create a table for comparing evidence from two sources",
    investing: "Make a checklist for challenging an investment thesis",
    tool: "Design a five-minute weekly review for {tool}",
    followUp:
      "Turn the first request in this chat into a checklist for reviewing the result",
    starter: "Turn a messy to-do list into a plan for today",
    rationale: "Start with a short example you can adapt to your own work.",
    label: "Draft it with me",
    instruction:
      "Ask me for one missing detail if needed, then draft an example here. Keep all changes in this chat.",
  },
  "zh-Hans": {
    [CONTENT_INDUSTRY_ID]: "把一个客户常问的问题改写成三条社媒文案",
    design: "做一份设计稿交付前的自查清单",
    consulting: "为第一次客户访谈准备五个问题",
    coaching: "设计一个课后复盘小练习",
    finance: "列一份排查重复报销的清单",
    operations: "为一项日常工作写一份交接模板",
    sales: "给暂时没回复的潜在客户拟一条跟进消息",
    software: "把一条缺陷报告整理成可复现的测试用例",
    research: "做一张表，对比两份资料的证据",
    investing: "列一份检验投资假设的反向问题清单",
    tool: "设计一套用 {tool} 做五分钟周复盘的流程",
    followUp: "根据这段对话的首个需求，列一份验收清单",
    starter: "把零散的待办事项整理成今天的计划",
    rationale: "先看一份简短的示例，再按你的实际情况调整。",
    label: "一起起草",
    instruction:
      "如果还缺信息，先问我一个关键问题，再在这里给出示例。只在对话中起草。",
  },
  "zh-Hant": {
    [CONTENT_INDUSTRY_ID]: "把一個客戶常問的問題改寫成三篇社群貼文",
    design: "做一份設計稿交付前的檢查清單",
    consulting: "為第一次客戶訪談準備五個問題",
    coaching: "設計一個課後反思練習",
    finance: "列一份排查重複報帳的清單",
    operations: "為一項日常工作寫一份交接範本",
    sales: "為暫時沒回覆的潛在客戶草擬一則跟進訊息",
    software: "把一份錯誤報告整理成可重現的測試案例",
    research: "做一張表，比較兩份資料的證據",
    investing: "列一份檢驗投資假設的提問清單",
    tool: "設計一套用 {tool} 進行五分鐘每週回顧的流程",
    followUp: "根據這段對話的第一個需求，列一份驗收清單",
    starter: "把零散的待辦事項整理成今天的計畫",
    rationale: "先看一份簡短的範例，再依你的實際情況調整。",
    label: "一起起草",
    instruction:
      "如果還缺資訊，先問我一個關鍵問題，再在這裡提供範例。只在對話中起草。",
  },
  "ja-JP": {
    [CONTENT_INDUSTRY_ID]: "お客様の質問をもとにSNSの投稿案を3つ作る",
    design: "デザイン納品前のチェックリストを作る",
    consulting: "顧客との初回面談で聞きたい質問を5つ考える",
    coaching: "セッション後の短い振り返り課題を作る",
    finance: "経費の二重計上を見つけるチェックリストを作る",
    operations: "定例業務の引き継ぎテンプレートを作る",
    sales: "返信のない見込み客へのフォロー文面を作る",
    software: "不具合報告から再現用テストケースを作る",
    research: "2つの資料の根拠を比較する表を作る",
    investing: "投資仮説を検証するための質問をまとめる",
    tool: "{tool} で毎週5分の振り返りをする手順を考える",
    followUp: "このチャットで最初に依頼した内容の確認リストを作る",
    starter: "散らばったタスクを今日の予定にまとめる",
    rationale: "短い例をもとに、自分の仕事に合わせて調整できます。",
    label: "一緒に下書きする",
    instruction:
      "必要なら先に質問を1つしてから、このチャット内だけで例を作ってください。",
  },
  "ko-KR": {
    [CONTENT_INDUSTRY_ID]: "고객 질문 하나로 소셜 미디어 게시물 세 개 만들기",
    design: "디자인 전달 전 검토 목록 만들기",
    consulting: "첫 고객 상담에서 물어볼 질문 다섯 개 준비하기",
    coaching: "세션 후 짧은 회고 활동 만들기",
    finance: "중복 비용을 찾는 점검표 만들기",
    operations: "반복 업무 인수인계 양식 만들기",
    sales: "답장이 없는 잠재 고객에게 보낼 후속 메시지 초안 쓰기",
    software: "버그 제보를 재현 가능한 테스트 케이스로 만들기",
    research: "두 자료의 근거를 비교하는 표 만들기",
    investing: "투자 가설을 검증할 질문 목록 만들기",
    tool: "{tool}에서 매주 5분 동안 돌아볼 항목 정하기",
    followUp: "이 대화의 첫 요청에 맞춰 결과 검토 목록 만들기",
    starter: "흩어진 할 일을 오늘의 계획으로 정리하기",
    rationale: "짧은 예시를 바탕으로 내 업무에 맞게 조정할 수 있어요.",
    label: "함께 초안 쓰기",
    instruction:
      "필요하면 먼저 질문을 하나 하고 이 채팅에서만 예시를 작성해 주세요.",
  },
  "de-DE": {
    [CONTENT_INDUSTRY_ID]:
      "Aus einer Kundenfrage drei Social-Media-Beiträge machen",
    design: "Eine Checkliste für die Designübergabe erstellen",
    consulting: "Fünf Fragen für das erste Kundengespräch vorbereiten",
    coaching: "Eine kurze Reflexionsübung für nach der Sitzung entwerfen",
    finance: "Eine Checkliste für doppelt erfasste Ausgaben erstellen",
    operations: "Eine Übergabevorlage für eine Routineaufgabe erstellen",
    sales: "Eine Nachricht zum Nachfassen bei ausbleibender Antwort entwerfen",
    software: "Aus einem Fehlerbericht einen reproduzierbaren Testfall machen",
    research: "Die Belege zweier Quellen in einer Tabelle vergleichen",
    investing: "Fragen zur kritischen Prüfung einer Anlagethese sammeln",
    tool: "Einen fünfminütigen Wochenrückblick mit {tool} planen",
    followUp:
      "Eine Prüfliste für das Ergebnis der ersten Anfrage in diesem Chat erstellen",
    starter: "Aus einer losen Aufgabenliste einen Tagesplan machen",
    rationale:
      "Ein kurzes Beispiel lässt sich leicht an deine Arbeit anpassen.",
    label: "Gemeinsam entwerfen",
    instruction:
      "Stell mir bei Bedarf eine Rückfrage und erstelle ein Beispiel nur in diesem Chat.",
  },
  "es-ES": {
    [CONTENT_INDUSTRY_ID]:
      "Convertir una pregunta de un cliente en tres publicaciones para redes",
    design: "Crear una lista de revisión antes de entregar un diseño",
    consulting:
      "Preparar cinco preguntas para la primera reunión con un cliente",
    coaching:
      "Diseñar un breve ejercicio de reflexión para después de una sesión",
    finance: "Crear una lista de comprobación para detectar gastos duplicados",
    operations: "Crear una plantilla para delegar una tarea habitual",
    sales: "Redactar un mensaje para un posible cliente que dejó de responder",
    software: "Convertir un informe de error en un caso de prueba reproducible",
    research: "Crear una tabla para contrastar la evidencia de dos fuentes",
    investing: "Preparar preguntas para poner a prueba una tesis de inversión",
    tool: "Diseñar una revisión semanal de cinco minutos con {tool}",
    followUp:
      "Crear una lista para revisar el resultado de la primera petición de este chat",
    starter: "Convertir una lista de tareas sueltas en un plan para hoy",
    rationale: "Empieza con un ejemplo breve que puedas adaptar a tu trabajo.",
    label: "Crear un borrador",
    instruction:
      "Si falta algún detalle, hazme una pregunta y prepara un ejemplo solo en este chat.",
  },
  "pt-BR": {
    [CONTENT_INDUSTRY_ID]:
      "Transformar uma dúvida de cliente em três posts para redes sociais",
    design: "Criar uma lista de revisão antes da entrega de um design",
    consulting:
      "Preparar cinco perguntas para a primeira reunião com um cliente",
    coaching: "Criar um exercício breve de reflexão para depois da sessão",
    finance: "Montar um checklist para identificar despesas duplicadas",
    operations: "Criar um modelo para repassar uma tarefa recorrente",
    sales:
      "Esboçar uma mensagem para um possível cliente que parou de responder",
    software: "Transformar um relato de erro em um caso de teste reproduzível",
    research: "Montar uma tabela para comparar evidências de duas fontes",
    investing: "Preparar perguntas para testar uma tese de investimento",
    tool: "Planejar uma revisão semanal de cinco minutos com {tool}",
    followUp:
      "Criar um checklist para revisar o resultado do primeiro pedido desta conversa",
    starter: "Transformar tarefas soltas em um plano para hoje",
    rationale:
      "Comece com um exemplo curto que você pode adaptar ao seu trabalho.",
    label: "Criar um rascunho",
    instruction:
      "Se faltar algum detalhe, faça uma pergunta e prepare um exemplo somente nesta conversa.",
  },
  "fr-FR": {
    [CONTENT_INDUSTRY_ID]:
      "Tirer trois publications pour les réseaux sociaux d’une question client",
    design: "Créer une liste de vérification avant de livrer une maquette",
    consulting: "Préparer cinq questions pour un premier entretien client",
    coaching: "Concevoir un court exercice de réflexion après une séance",
    finance: "Lister les vérifications pour repérer les dépenses en double",
    operations: "Créer un modèle de passation pour une tâche récurrente",
    sales: "Préparer une relance pour un prospect qui ne répond plus",
    software: "Transformer un rapport de bug en cas de test reproductible",
    research: "Comparer les preuves de deux sources dans un tableau",
    investing: "Préparer des questions pour tester une thèse d’investissement",
    tool: "Préparer un bilan hebdomadaire de cinq minutes avec {tool}",
    followUp:
      "Lister les points à vérifier pour la première demande de cette conversation",
    starter: "Organiser des tâches éparses en un programme pour aujourd’hui",
    rationale: "Partez d’un exemple court à adapter à votre travail.",
    label: "Préparer un brouillon",
    instruction:
      "Au besoin, pose-moi une question, puis rédige un exemple uniquement dans cette conversation.",
  },
  "it-IT": {
    [CONTENT_INDUSTRY_ID]:
      "Trasformare una domanda di un cliente in tre post social",
    design:
      "Creare una lista di controlli prima di consegnare un progetto grafico",
    consulting: "Preparare cinque domande per il primo incontro con un cliente",
    coaching: "Preparare un breve esercizio di riflessione dopo una sessione",
    finance: "Creare una lista di controlli per individuare spese duplicate",
    operations:
      "Preparare un modello di passaggio di consegne per un’attività ricorrente",
    sales:
      "Scrivere una bozza per ricontattare un potenziale cliente che non risponde",
    software: "Trasformare una segnalazione di errore in un test riproducibile",
    research: "Creare una tabella per confrontare le prove di due fonti",
    investing:
      "Preparare domande per mettere alla prova una tesi di investimento",
    tool: "Progettare una revisione settimanale di cinque minuti con {tool}",
    followUp:
      "Creare una lista per verificare il risultato della prima richiesta di questa chat",
    starter:
      "Trasformare un elenco disordinato di attività in un piano per oggi",
    rationale: "Parti da un breve esempio da adattare al tuo lavoro.",
    label: "Preparare una bozza",
    instruction:
      "Se necessario, fammi una domanda e prepara un esempio solo in questa chat.",
  },
  "id-ID": {
    [CONTENT_INDUSTRY_ID]:
      "Ubah satu pertanyaan pelanggan menjadi tiga unggahan media sosial",
    design: "Buat daftar periksa sebelum menyerahkan desain",
    consulting: "Siapkan lima pertanyaan untuk pertemuan pertama dengan klien",
    coaching: "Rancang latihan refleksi singkat setelah sesi",
    finance: "Buat daftar periksa untuk menemukan pengeluaran ganda",
    operations: "Buat templat serah terima tugas rutin",
    sales:
      "Susun pesan tindak lanjut untuk calon pelanggan yang berhenti membalas",
    software: "Ubah laporan bug menjadi kasus uji yang bisa diulang",
    research: "Buat tabel untuk membandingkan bukti dari dua sumber",
    investing: "Siapkan pertanyaan untuk menguji tesis investasi",
    tool: "Rancang tinjauan mingguan lima menit dengan {tool}",
    followUp:
      "Buat daftar periksa untuk menilai hasil permintaan pertama di obrolan ini",
    starter: "Ubah daftar tugas acak menjadi rencana hari ini",
    rationale:
      "Mulai dengan contoh singkat yang bisa disesuaikan dengan pekerjaan Anda.",
    label: "Buat draf bersama",
    instruction:
      "Jika perlu, ajukan satu pertanyaan lalu buat contoh hanya di obrolan ini.",
  },
  "hi-IN": {
    [CONTENT_INDUSTRY_ID]: "ग्राहक के एक सवाल से तीन सोशल मीडिया पोस्ट बनाएँ",
    design: "डिज़ाइन सौंपने से पहले जाँच की सूची बनाएँ",
    consulting: "ग्राहक से पहली मुलाकात के लिए पाँच सवाल तैयार करें",
    coaching: "सत्र के बाद आत्मचिंतन के लिए एक छोटा अभ्यास बनाएँ",
    finance: "दो बार दर्ज हुए खर्चों को खोजने की चेकलिस्ट बनाएँ",
    operations: "नियमित काम सौंपने के लिए एक टेम्पलेट बनाएँ",
    sales: "जवाब न देने वाले संभावित ग्राहक के लिए संदेश का मसौदा लिखें",
    software: "बग रिपोर्ट से समस्या दोहराने के लिए टेस्ट केस बनाएँ",
    research: "दो स्रोतों के प्रमाणों की तुलना के लिए तालिका बनाएँ",
    investing: "निवेश की धारणा को परखने के लिए सवाल तैयार करें",
    tool: "{tool} के साथ पाँच मिनट की साप्ताहिक समीक्षा की योजना बनाएँ",
    followUp: "इस चैट के पहले अनुरोध के नतीजे की जाँच के लिए सूची बनाएँ",
    starter: "बिखरे हुए कामों की सूची से आज की योजना बनाएँ",
    rationale:
      "एक छोटे उदाहरण से शुरू करें जिसे आप अपने काम के अनुसार बदल सकते हैं।",
    label: "साथ मिलकर मसौदा बनाएँ",
    instruction:
      "ज़रूरत हो तो पहले मुझसे एक सवाल पूछें और उदाहरण सिर्फ़ इसी चैट में लिखें।",
  },
} satisfies Record<UserLocale, Copy>;

export function onboardingPreset(
  locale: UserLocale,
  scenario: Exclude<Scenario, "tool"> | { readonly tool: string },
): OnboardingCard {
  const words = copy[locale];
  const title =
    typeof scenario === "string"
      ? words[scenario]
      : words.tool.replace("{tool}", () => {
          return scenario.tool;
        });
  return {
    title,
    label: words.label,
    rationale: words.rationale,
    prompt: `${title}\n\n${words.instruction}`,
  };
}
