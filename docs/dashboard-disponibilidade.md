# Dashboard de disponibilidade

## Fluxo atual

O coletor grava os resultados em `ping_sample`. O agendador de agregação processa os IDs confirmados em lotes transacionais, atualizando somente os registros de resolução 60000 (1 minuto) em `ping_aggregate` e o cursor durável. Pings atrasados aceitos dentro da janela de reprocessamento atualizam o minuto de medição original, inclusive após reinício. O mesmo agendador executa a compactação sequencial do histórico vencido. A ativação, a frequência e o tamanho do lote são configuráveis em **Configuração → Serviços**. A retenção e o intervalo de limpeza permanecem em **Configuração → Disponibilidade**. Não existe mais agendador de publicação, snapshot ou cache de indicadores.

O backend consulta somente os hosts e o período solicitados nas APIs de disponibilidade, painéis de equipamentos, mapa e indicadores de grupos. Cada consulta usa histórico consolidado e contadores aditivos (respostas saudáveis, degradadas, perdas, erros, soma da latência e minutos válidos). Percentuais e médias são calculados com os contadores, não pela média de percentuais. Os objetos gerados existem apenas durante a requisição. O limite temporal dos períodos relativos é `ping_aggregation_progress.complete_through`; o minuto em curso não é considerado.

## Resoluções e retenções

| Resolução | Retenção padrão (dias) |
| --- | ---: |
| 1 minuto | 15 |
| 2 minutos | 30 |
| 5 minutos | Indefinida |

O armazenamento ativo em `ping_aggregate` usa 1, 2 e 5 minutos. A chave é (host_id, target, resolution, bucket_at). Os resumos contêm contadores, cobertura e extremos de latência quando conhecidos. Em uma base nova, nos primeiros 15 dias só existe histórico por minuto. A idade é medida desde a coleta original: ao ultrapassar a retenção de 1 minuto, os dados passam para 2 minutos (padrão 15 dias); ao ultrapassar a retenção de 2 minutos, passam para 5 minutos (padrão 30 dias). A resolução de 5 minutos é final e permanente. As resoluções legadas de 10 minutos até 2 dias já materializadas permanecem legíveis e não são reagrupadas nem excluídas por idade; seus cortes publicados são preservados para evitar dupla contagem. A migração cancela as promoções parciais obsoletas sem apagar os dados; as cópias incompletas de destino permanecem fora da faixa legível. Não se reconstrói granularidade de 5 minutos de dados previamente compactados.

Cada transferência grava exclusivamente o próximo nível, em transações de até o limite configurado de registros de origem. Um intervalo parcialmente processado persiste seu limite e cursor em `ping_history_promotion`, atomicamente com as contribuições ao destino. A origem continua visível e não pode ser excluída até a última transação, que avança a marca durável em `ping_history_retention` e remove o cursor parcial. A ingestão não reabre minutos já congelados para compactação; outros minutos elegíveis continuam recebendo pings atrasados. A retomada respeita o intervalo já iniciado mesmo se a retenção for alterada. Os registros anteriores à marca deixam de participar das consultas imediatamente, mesmo antes da exclusão física. O cursor bruto marca as amostras já processadas. A limpeza, quando habilitada, exclui dados marcados em transações limitadas pelo tamanho de lote configurado, respeitando também a retenção bruta opcional. Os cortes preservam blocos completos, podendo ultrapassar ligeiramente a idade configurada. Para a transição não divisível (2 → 5 minutos), os resumos são subdivididos nas fronteiras necessárias antes da compactação, preservando contadores exatos. Aumentar a retenção não restaura granularidade já removida. A retenção fina deve cobrir a janela de reprocessamento.

A consulta seleciona blocos completos de diferentes resoluções, sem contagem duplicada. Quando o histórico fino já expirou, as bordas dos intervalos são ajustadas aos blocos ainda disponíveis; um período que não contém um bloco completo deve ser ampliado. Os dados não são interpolados. As fronteiras de alteração da política de classificação também dividem os blocos para preservar as regras históricas.

O relatório de indisponibilidade por minuto exige histórico de um minuto (por exemplo, para contar minutos atingidos e minutos com perda total). Períodos fora dessa retenção têm cobertura parcial ou indisponível; agregações maiores não permitem reconstruir os minutos individuais.

## Agrupamento automático da apresentação

| Período | Agrupamento |
| --- | --- |
| 5, 15 e 30 minutos; 1 e 3 horas | 1 minuto |
| 6 horas | 5 minutos |
| 8 horas (compatibilidade) | 15 minutos |
| 12 horas e 1 dia | 10 minutos |
| 2 dias | 30 minutos |
| 7 dias | 1 hora |
| 30 dias | 12 horas |
| 3 meses | 1 dia |
| 6 meses, 1 ano e 2 anos | 2 dias |

## Migração

A inicialização não copia nem percorre o histórico de `ping_minute`. Cria `ping_aggregate_history`, uma visão SQL não materializada que combina as fontes existentes. A chave já copiada por uma tentativa interrompida pertence a `ping_aggregate`; a cópia legada fica invisível para não duplicar contadores. Os minutos novos são gravados em `ping_aggregate`; pings atrasados atualizam a fonte que já possui a chave, respeitando o limite congelado. O cursor bruto, as marcas e os cursores parciais de retenção permanecem intactos.

O agendador lê a visão e compacta os minutos vencidos diretamente para 2 minutos, depois para 5 minutos, com as mesmas retenções e limites por transação. A etapa de 1 minuto → 2 minutos em Configuração → Serviços inclui as duas fontes. O serviço de limpeza remove somente registros abaixo do corte publicado, inclusive cópias legadas redundantes, e retira a tabela legada e sua referência na visão somente quando vazia. A limpeza e a agregação compartilham o bloqueio do cursor durante a transição. Não há prazo fixo para finalizar: depende da retenção, do volume, dos lotes e da ativação dos serviços.

A primeira agregação (em segundo plano, não na inicialização) descarta rollups antigos redundantes quando a base por minuto é autoritativa (`rollup_format` anterior a 3, sem evidências de histórico exclusivo em resolução maior). Não copia esses rollups. Se não houver minutos ou existirem cortes que indiquem histórico exclusivo, a agregação falha de forma segura e requer recuperação específica. Consolidações já publicadas no formato 3 continuam legíveis. A tabela de checkpoint de uma migração anterior, se existir, permanece intacta e não é utilizada na transição.

Pare a versão anterior antes de atualizar; não execute as versões simultaneamente. Faça backup e confira espaço livre: novos resumos, WAL e índices ainda ocupam espaço; DELETE não reduz imediatamente o tamanho físico de uma tabela. A remoção final da tabela legada libera seus arquivos. Não reverta para uma versão antiga depois de iniciar novas gravações sem um plano de recuperação.

Monitore `LEGACY_AGGREGATE_TRANSITION_READY`, `LEGACY_AGGREGATE_ROLLUPS_DISCARDED`, `LEGACY_AGGREGATE_TRANSITION_CLEANUP`, `MINUTE_BATCH_COMMITTED`, `HISTORY_CASCADE_PREPARED` e `HISTORY_RETENTION` no log de indicadores.

## Validação

`HistoryRetentionTests`, `HistoricalAvailabilityTests`, `MinuteAggregationTests`, `PolicyHistoryTests` e `DashboardTests` verificam os contadores, as retenções, consultas após reinício, janelas, regras históricas, idempotência e contrato HTTP. Faça uma medição de carga em PostgreSQL com o volume real antes de reduzir a frequência de consulta da web ou ampliar o inventário.

### Limpeza de pings brutos

O serviço dedicado de limpeza não consulta o menor ou maior horário/ID da tabela inteira.
A cada ciclo captura o `raw_cursor_id` confirmado, e percorre intervalos limitados de IDs em
`ping_sample`; cada transação exclui apenas pings anteriores ao corte de retenção e dentro
do cursor. O andamento em `ping_raw_cleanup_progress` é confirmado atomicamente com o
DELETE. O prefixo definitivamente vazio é preservado entre ciclos, mas registros ainda jovens
são reavaliados nas próximas varreduras, inclusive com medições fora de ordem por ID.
Timeouts reduzem a faixa e o lote, com retentativas limitadas; um ciclo incompleto retoma o
checkpoint confirmado. A limpeza de comprovantes e dos resumos marcados permanece separada.

Em **Configuração → Disponibilidade → Retenção de dados → Limpeza**, configure o intervalo
em minutos, lote de exclusão, faixa de IDs, timeout por consulta, tentativas e espera. A
configuração anterior em horas é convertida automaticamente. O botão Executar limpeza agora
usa as configurações salvas, inicia em segundo plano e não permite execuções simultâneas.
Os eventos `CLEANUP_RAW_STARTED`, `CLEANUP_RAW_SCAN`, `CLEANUP_RAW_BATCH`,
`CLEANUP_RAW_TIMEOUT`, `CLEANUP_RAW_PAUSED`, `CLEANUP_RAW_FAILED` e
`CLEANUP_RAW_FINISHED` permitem acompanhar o resultado no log de indicadores.
