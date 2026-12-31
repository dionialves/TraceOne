# Dashboard de disponibilidade

## Fluxo atual

O coletor grava os resultados em `ping_sample`. O agendador de agregação processa os IDs confirmados em lotes transacionais, atualizando somente os registros de resolução 60000 (1 minuto) em `ping_aggregate` e o cursor durável. Pings atrasados aceitos dentro da janela de reprocessamento atualizam o minuto de medição original, inclusive após reinício. O mesmo agendador executa a compactação sequencial do histórico vencido. A ativação, a frequência e o tamanho do lote são configuráveis em **Configuração → Serviços**. A retenção e o intervalo de limpeza permanecem em **Configuração → Disponibilidade**. Os resumos permanecem a fonte de verdade.

## Publicação progressiva

O processo dedicado de **Configuração → Serviços → Indicadores de disponibilidade** começa em segundo plano, por padrão 30 segundos após a inicialização. Aguarda a agregação indicar histórico pronto e o primeiro minuto completo. A criação das tabelas auxiliares não copia histórico. A versão anterior da aplicação deve ser parada antes da atualização, pois desconhece o registro de correções.

1. O serviço lê do minuto consolidado mais recente para o passado pela visão `ping_aggregate_history`, seguindo as fronteiras publicadas de cada resolução. Um lote histórico termina no limite de um período ou ao atingir a quantidade configurada, incluindo todos os hosts do último horário lido. Cada lote alimenta as janelas que o contêm. Intervalos vazios também contam para o progresso.
2. O cursor em `indicator_service` e os inícios alinhados em `indicator_window` são confirmados na mesma transação que os contadores por período, host, destino e política em `availability_indicator`, os pontos em `ping_trend` e os limites por destino em `indicator_endpoint`. Uma janela só é exibida quando a varredura chegou ao início correspondente. O período de 8 horas continua disponível por compatibilidade.
3. A cada lote, o serviço verifica a chegada de novos minutos e dá prioridade à atualização das janelas. Acrescenta os valores novos e subtrai os que expiraram. Se a compactação já absorveu uma borda parcial, o serviço substitui o ponto afetado. Pings atrasados de minutos fechados entram em `indicator_late` na transação de agregação, com a variação da cobertura. A correção só é aplicada se já houve leitura daquele trecho. A confirmação do lote remove as correções consumidas.
4. O dashboard combina os contadores publicados dos destinos selecionados e soma os pontos do gráfico, preservando as políticas históricas. Mapas e totais de grupos dispensam a série. Enquanto uma janela não estiver pronta, a tela indica carregamento. A atualização automática usa `knownVersion` e recebe HTTP 204 quando a publicação não mudou. A seleção e o inventário são revalidados em uma leitura completa ao menos a cada minuto quando a atualização da tela é mais frequente.

O serviço usa uma transação por vez e libera a conexão durante as pausas. O padrão para novas instalações é 1.000 registros por lote histórico, 250 ms de pausa e 5 segundos por consulta no PostgreSQL. A quantidade de gravações pode ser superior ao lote, porque cada contribuição afeta várias janelas. A leitura histórica começa com janelas de até 10 minutos, preservando os registros do mesmo instante. Um timeout reduz lote e janela. Há pausa se o Hikari indicar fila ou se o uso atingir o limite configurado na Agregação de dados (70% por padrão). A aplicação limita o cálculo de disponibilidade a duas leituras padrão simultâneas e uma consulta personalizada por instância. Intervalos personalizados ou agrupamentos explícitos reutilizam os blocos publicados de `ping_trend`, consultando o histórico apenas para os trechos restantes, com limite de 10 segundos na transação. Consultas excedentes recebem HTTP 429.

### Consulta personalizada híbrida

- O backend seleciona blocos completos de `ping_trend`, do maior para o menor, contidos em cada intervalo de apresentação (já dividido nas fronteiras de política). A seleção respeita `indicator_window`, `indicator_service.loaded_from` e `through_at`, além das resoluções históricas publicadas. Blocos de janelas diferentes nunca se sobrepõem na mesma consulta.
- As bordas parciais, lacunas de publicação e células afetadas por correções pendentes em `indicator_late` são lidas diretamente de `ping_aggregate_history`. Mais de 1.000 correções pendentes no intervalo acionam o fallback integral. Sem projeção disponível, a consulta continua funcionando pelo histórico. O plano e as leituras compartilham a transação read-only/repeatable-read existente.
- A consulta soma os contadores, as latências e a cobertura, sem calcular médias de percentuais ou reconstruir granularidade expirada. A tabela `availability_indicator` continua atendendo períodos relativos; a consulta personalizada tem gráficos e precisa dos blocos temporais de `ping_trend`.
- No dashboard personalizado, o navegador solicita todas as linhas da seleção (até 10.000) uma vez e aplica pesquisa, ordenação e paginação localmente. Os totais e gráficos permanecem inalterados. Acima do limite, mantém-se a paginação do servidor. A troca de período ou uma nova consulta volta a validar o histórico. Não há snapshot global nem nova tabela. O evento `HISTORICAL_INDICATOR_QUERY` em `indicators.log` registra células reutilizadas, segmentos de histórico, hosts e duração da leitura para avaliar o ganho em produção.

### Operação após o deploy

- Acompanhe a faixa processada, o atraso em relação à agregação e os últimos 100 lotes confirmados na página do serviço. O percentual representa tempo verificado, não disponibilidade ou cobertura de medições. Os logs de falha usam `INDICATOR_BATCH_FAILED` em `indicators.log`.
- Observe uso de disco, WAL, espera de I/O e conexões durante a primeira carga. Se o processamento pesar no servidor, aumente a pausa ou reduza o lote. O tempo de publicação depende da vazão real. O seletor mantém o período escolhido, por isso pode ser útil selecionar 5 minutos durante a primeira carga.
- Desativar o serviço interrompe o processamento entre lotes e preserva os valores publicados com indicação de atraso. A ingestão e a agregação continuam. As correções ficam pendentes e podem ocupar espaço durante uma pausa prolongada. A retomada usa os cursores persistidos. Não execute versões antigas que gravem minutos sem registrar correções.
- O histórico mantém sua política de retenção. A tabela de tendências guarda apenas as contribuições das janelas de apresentação. Não há snapshot global em memória.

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

Em **Configuração → Serviços → Limpeza de dados**, configure o intervalo
em minutos, lote de exclusão, máximo de lotes por etapa e ciclo, faixa de IDs, timeout por consulta de dados brutos, tentativas e espera. A
configuração anterior em horas é convertida automaticamente. O botão Executar limpeza agora
usa as configurações salvas, inicia em segundo plano e não permite execuções simultâneas.
Os eventos `CLEANUP_RAW_STARTED`, `CLEANUP_RAW_SCAN`, `CLEANUP_RAW_BATCH`,
`CLEANUP_RAW_TIMEOUT`, `CLEANUP_RAW_PAUSED`, `CLEANUP_RAW_FAILED`,
`CLEANUP_RAW_FINISHED` e `CLEANUP_RAW_LIMIT` permitem acompanhar o resultado no log de indicadores.

A página de limpeza mantém os últimos 1.000 ciclos em `ping_cleanup_execution`, com
disparo automático/manual, status, duração, lotes confirmados, retentativas de timeout
e totais removidos por tabela. O limite de lotes vale separadamente para pings brutos,
comprovantes e resumos; ao atingi-lo a etapa seguinte ainda pode executar e o ciclo
seguinte usa o checkpoint existente. As regras de elegibilidade não mudam. O histórico
operacional é atualizado após cada transação de exclusão; uma falha de telemetria ou
interrupção exatamente entre os commits pode deixar a contagem incompleta, sem afetar
o checkpoint de limpeza. A retenção de dados continua em Configuração → Disponibilidade.
