# ScriptPing

Monitor de latência com Java 21, Spring Boot, Thymeleaf, HTMX e PostgreSQL em Docker.

## Executar

Pré-requisitos: JDK 21, Maven 3.6.3+, Docker com Compose e o coletor Go descrito em [Operação do coletor](docs/coletor-icmp.md). Você pode executar Spring e PostgreSQL em contêineres separados (veja abaixo), ou rodar Java localmente com apenas o banco em Docker.

1. Crie sua configuração:

```sh
cp .env.example .env
```

2. Edite `.env`:

```dotenv
ZABBIX_URL=https://seu-zabbix/api_jsonrpc.php
ZABBIX_USERNAME=seu-usuario
ZABBIX_PASSWORD='sua-senha-zabbix'
POSTGRES_HOST=localhost
POSTGRES_PORT=5432
POSTGRES_DB=scriptping
POSTGRES_USER=scriptping
POSTGRES_PASSWORD='sua-senha-postgres'
```

Use valores literais em uma linha. Aspas simples permitem senhas com espaços, `#` e `$`; não coloque apóstrofos dentro dessas aspas. Não use interpolação de outras variáveis dentro do `.env`. O arquivo é carregado automaticamente do diretório de execução, tanto com Maven quanto com o JAR. Variáveis já definidas no ambiente têm prioridade. `.env` está ignorado pelo Git; apenas `.env.example` é versionado.

3. Com Docker em execução, inicie o banco e depois a aplicação:

```sh
docker compose up -d --wait postgres
# Inicie o coletor local em Linux conforme docs/coletor-icmp.md.
mvn spring-boot:run
```

Abra http://localhost:8080. As tabelas e índices são criados automaticamente no PostgreSQL. Sem credenciais do Zabbix, a aplicação abre o painel vazio com instruções, desde que o banco esteja disponível.

Para gerar e executar o JAR, na pasta que contém `.env`:

```sh
mvn clean package
java -jar target/scriptping-1.0.0.jar
```

## Servidor: Spring e PostgreSQL em contêineres separados

Pré-requisitos no servidor: Git, [Docker Engine](https://docs.docker.com/engine/install/) e Docker Compose v2 ou superior. Não é necessário instalar Java ou Maven no servidor; o Docker compila e testa o projeto em uma etapa de build e gera a imagem final com Java 21, além da imagem independente do coletor Go.

```sh
git clone https://github.com/dionialves/Routiva.git
cd Routiva
cp .env.example .env
nano .env
```

Preencha `ZABBIX_URL`, `ZABBIX_USERNAME`, `ZABBIX_PASSWORD` e `POSTGRES_PASSWORD`. As credenciais são lidas do `.env` em tempo de execução e não entram na imagem. Para acesso direto pela rede:

```dotenv
APP_BIND_ADDRESS=0.0.0.0
APP_PORT=8080
```

Inicie os três serviços (Java, Go e PostgreSQL):

```sh
docker compose up -d --build --wait
docker compose ps
docker compose logs --tail=100 app
```

Abra `http://IP_DO_SERVIDOR:8080/hosts` ou `/grupos`. Libere a porta TCP 8080 no firewall da rede/servidor quando necessário. O painel não tem autenticação; este exemplo é para a rede de testes.

O serviço `app` aguarda o healthcheck do PostgreSQL. Ele se conecta a `postgres:5432` pela rede interna do Compose, independentemente de `POSTGRES_HOST`/`POSTGRES_PORT` no `.env` (essas duas opções continuam servindo ao modo Java local). Dentro do contêiner, o Spring sempre escuta em `0.0.0.0:8080`; `APP_PORT` controla a porta publicada no servidor. O banco permanece acessível no servidor apenas por loopback. Seu volume `postgres_data` é preservado.

Java e Go rodam sem privilégios de administrador. O Compose permite ICMP somente no serviço `collector`, por `ping_group_range`, e compartilha o Unix Domain Socket com o Java. O coletor precisa ter rota para os hosts; Java precisa alcançar o Zabbix. Para verificar a saúde e os contadores do motor:

```sh
docker compose exec collector routiva-collector --health
```

A saúde da aplicação é verificada por `/actuator/health`, incluindo a conexão com o banco. Falhas ICMP de hosts aparecem nos cards e não deixam o contêiner indisponível. `restart: unless-stopped` reinicia contêineres após falha do processo ou reinício do Docker; um healthcheck com falha, sozinho, não reinicia o contêiner.

### Acompanhar o coletor e interpretar as métricas

Execute na pasta do projeto, no servidor:

```sh
docker compose exec -T collector routiva-collector --health | jq
```

`docker compose exec` executa um comando dentro do serviço `collector`. A opção `-T` desativa o terminal interativo, facilitando encaminhar a saída pelo pipe (`|`). O programa `routiva-collector --health` consulta o processo Go em execução pelo socket local e retorna sua identificação e métricas em JSON; ele não inicia outro motor de coleta. O `jq` formata esse JSON com indentação e deve estar instalado no servidor, não no container. Sem `jq`, retire `| jq` para ver a saída original.

Para atualizar a leitura a cada dois segundos, se `watch` estiver instalado no servidor:

```sh
watch -n 2 'docker compose exec -T collector routiva-collector --health | jq'
```

Encerre o acompanhamento com `Ctrl+C`. A consulta é uma fotografia do estado atual, não um histórico de eventos nem uma lista de lotes.

| Campo | Significado e unidade |
| --- | --- |
| `collector_id` | Identificador persistente da fila do coletor. Permanece após reinícios enquanto o volume `collector_data` for preservado; junto ao ID do lote, permite deduplicar entregas. |
| `protocol_version` | Versão do protocolo de comunicação entre Java e Go; atualmente `1`. Não é a versão do aplicativo. |
| `metrics` | Objeto que reúne os indicadores abaixo. |

Os contadores do motor reiniciam com o processo; `queue_dropped_total` permanece no SQLite. A identidade pode permanecer igual após um reinício. Valores instantâneos e tempos da última ocorrência não são médias.

| Campo em `metrics` | Significado e unidade |
| --- | --- |
| `ack_latency_ns` | Tempo entre o envio e o recebimento do ACK do último lote confirmado, em nanossegundos. Inclui transporte, espera e persistência no Java/banco; não é somente latência de rede. |
| `active_hosts` | Quantidade atual de hosts configurados no agendador. |
| `collection_errors_total` | Total acumulado de tentativas encerradas por erro interno de coleta, por exemplo falha de recepção ou encerramento do motor. Não representa perda de rede. |
| `connections_total` | Total acumulado de sessões de coleta aceitas pelo Go, incluindo reconexões. Não conta consultas `--health` nem representa conexões simultâneas. |
| `cpu_seconds` | Tempo acumulado de CPU do processo Go, somando usuário e sistema, em segundos. Não é percentual de CPU nem tempo desde a inicialização. |
| `dropped_total` | Total acumulado de resultados descartados por falta de espaço no buffer de resultados ou na fila de lotes. Não é quantidade de pings sem resposta. |
| `queue_bytes`, `queue_max_bytes` | Payload pendente em disco e orçamento configurado, em bytes; não inclui overhead SQLite. |
| `send_window`, `in_flight_batches` | Janela negociada na conexão e lotes enviados ainda sem ACK. |
| `queue_batches`, `queue_oldest_age_seconds` | Lotes persistidos e idade do mais antigo. |
| `queue_dropped_total` | Descartes persistentes por tamanho/idade; também compõe `dropped_total`. |
| `forming_results` | Resultados reunidos para o próximo lote, ainda em RAM. |
| `sqlite_append_*`, `sqlite_read_*`, `sqlite_ack_*` | Tempos de espera, operação e commit do SQLite; consulte [diagnóstico](docs/fila-persistente.md#caminho-sqlite-e-diagnóstico). |
| `sqlite_ack_last_batches` | Lotes removidos no último grupo de ACKs confirmado no SQLite. |
| `storage_errors_total`, `persistence_healthy` | Falhas locais de armazenamento e estado atual (1 saudável, 0 falhando). |
| `goroutines` | Quantidade atual de goroutines, as tarefas concorrentes do runtime Go. Não é quantidade de hosts nem de threads do sistema operacional. |
| `heap_bytes` | Bytes atualmente alocados no heap do Go. Divida por `1048576` para MiB. Não representa toda a memória do container. |
| `icmp_errors_total` | Total acumulado de tentativas encerradas por erro ICMP correlacionado, como destino inalcançável. Entra como perda de rede. |
| `pending` | Quantidade atual de tentativas de ping admitidas e ainda não concluídas, podendo incluir espera de envio. Não é quantidade de lotes pendentes. |
| `processing_latency_ns` | Atraso local entre a recepção do último evento de resposta e seu processamento pelo motor, em nanossegundos. Não é o RTT do host. |
| `receive_errors_total` | Total acumulado de erros ao ler o socket ICMP. Uma falha pode encerrar várias tentativas e aumentar `collection_errors_total`. |
| `replies_total` | Total acumulado de respostas válidas que concluíram tentativas com sucesso. Respostas duplicadas, tardias ou sem correspondência não aumentam esse contador. |
| `result_buffer` | Quantidade de resultados na fila interna do motor somada aos resultados dos lotes ainda não confirmados, incluindo o lote enviado que aguarda ACK. Não inclui resultados temporariamente reunidos para formar o próximo lote. Não é uma contagem de lotes. |
| `scheduler_lag_ns` | Último atraso observado entre o horário planejado e o processamento do agendamento, em nanossegundos. |
| `scheduler_max_lag_ns` | Maior atraso de agendamento observado nesta execução, em nanossegundos. Pode continuar alto após um incidente já resolvido. |
| `send_errors_total` | Total acumulado de tentativas encerradas por falha local no envio ICMP. Não é timeout do destino. |
| `sent_total` | Total acumulado de envios ICMP concluídos sem erro local. Não conta lotes enviados nem garante resposta do destino. |
| `skipped_total` | Total acumulado de oportunidades de coleta puladas por atraso do agendador ou limites de fila de envio/pendências. Não entra como perda de rede. |
| `timeouts_total` | Total acumulado de tentativas expiradas sem resposta válida dentro do prazo. Entra como perda de rede. |

Campos terminados em `_ns` usam nanossegundos: divida por `1000000` para milissegundos. Por exemplo, `ack_latency_ns: 126078521` equivale a aproximadamente **126,08 ms** para a última confirmação.

Para exibir um resumo com nomes mais claros e unidades convertidas:

```sh
docker compose exec -T collector routiva-collector --health | jq '{
  coletor: .collector_id,
  hosts_monitorados: .metrics.active_hosts,
  pings_pendentes: .metrics.pending,
  resultados_no_buffer: .metrics.result_buffer,
  resultados_descartados: .metrics.dropped_total,
  ultima_confirmacao_ms: (.metrics.ack_latency_ns / 1000000),
  pings_enviados: .metrics.sent_total,
  respostas_recebidas: .metrics.replies_total,
  timeouts: .metrics.timeouts_total,
  erros_de_envio: .metrics.send_errors_total,
  memoria_heap_MiB: (.metrics.heap_bytes / 1048576)
}'
```

**Como interpretar o fluxo:** o Go persiste os lotes no SQLite local e envia até 16 lotes sem esperar cada ACK individual. Java reúne vários lotes e grava os pings brutos em `ping_sample` com seus recibos na mesma transação; após o commit envia ACK e Go remove o lote da fila persistente. A análise ocorre separadamente, a cada 60 segundos, e atualiza os resumos de minuto, rollups e alterações do painel. O ACK não depende da conclusão da análise. `RAW_GROUP_COMMITTED` informa lotes por transação e tempos de espera, inserção e commit. Consulte [fila persistente e agregação agendada](docs/fila-persistente.md).

Compare leituras ao longo do tempo: aumento de `dropped_total` indica novos descartes; queda de `result_buffer` indica redução do acúmulo naquele intervalo. Um buffer estável, sozinho, não comprova equilíbrio, pois pode coexistir com descartes. Para calcular uma taxa, divida a diferença de um contador pelo tempo entre as consultas. A saída atual não expõe os IDs dos lotes pendentes nem separa lotes aguardando envio daqueles aguardando ACK.

Para acompanhar os logs disponíveis dos dois processos:

```sh
docker compose logs -f --timestamps --tail=100 collector app
```

O Docker captura os logs gerais dos processos. O coletor também mantém um **arquivo sequencial de eventos por lote**, com mensagens e campos em inglês, em `/var/log/routiva/collector.log`. Não registra pings, IPs ou resultados individuais.

### Arquivo de log dos lotes

O arquivo permite acompanhar o caminho de cada lote: criação → envio ao Java → recebimento e validação do ACK → remoção da fila persistente. Também registra reconexões, reenvios, descartes e o estado das filas. As mensagens são em inglês e não incluem pings individuais.

O caminho `/var/log/routiva/collector.log` fica **dentro do container `collector`**, no volume `collector_logs`; não é um arquivo criado diretamente na pasta do projeto no servidor. Execute os comandos abaixo na pasta do projeto, onde está o `compose.yaml`.

#### Ativar e abrir o log

Após atualizar o código, reconstrua o coletor para ativar o arquivo e o volume persistente:

```sh
docker compose up -d --build --wait collector
```

A recriação recupera os lotes no volume `collector_data`; resultados ainda em buffers de memória podem ser perdidos. Na primeira atualização a partir da versão sem SQLite, os lotes antigos ainda estão somente em memória. Essa etapa é necessária para aplicar a implementação, não a cada consulta do log.

Para abrir as últimas 100 linhas, sem continuar acompanhando:

```sh
docker compose exec -T collector tail -n 100 /var/log/routiva/collector.log
```

Para acompanhar novos eventos em tempo real, inclusive após rotação:

```sh
docker compose exec -T collector tail -n 100 -F /var/log/routiva/collector.log
```

Pressione `Ctrl+C` para sair do acompanhamento; isso não para o coletor. `-n 100` seleciona as últimas 100 linhas e `-F` continua seguindo o arquivo quando ele é substituído pela rotação.

#### Consultar um lote e abrir arquivos anteriores

Para consultar somente os eventos de um lote (substitua a identidade do coletor e o número):

```sh
docker compose exec -T collector cat /var/log/routiva/collector.log | grep -F 'collector_id=ID_DO_COLETOR ' | grep -E 'batch_id=123( |$)'
```

O arquivo ativo contém os eventos mais recentes. Arquivos anteriores são `collector.log.1` (o mais recente dos arquivos rotacionados), `collector.log.2` e assim por diante. Para exportar o arquivo ativo:

```sh
docker compose cp collector:/var/log/routiva/collector.log ./collector-export.log
```

Depois, abra a cópia no servidor com um editor de texto ou com `less`, se instalado:

```sh
less collector-export.log
```

No `less`, use as setas para navegar, `/ACK_RECEIVED` para pesquisar e `q` para sair. A cópia é uma fotografia do arquivo; ela não recebe novos eventos.

Para listar os arquivos disponíveis e consultar as últimas linhas do arquivo anterior:

```sh
docker compose exec -T collector ls -lh /var/log/routiva
docker compose exec -T collector tail -n 100 /var/log/routiva/collector.log.1
```

O arquivo `.1` só existe depois da primeira rotação. Se o arquivo ativo ainda não existir, confira se o serviço atualizado está em execução com `docker compose ps collector` e procure erros em `docker compose logs --tail=100 collector`.

#### Entender os eventos

Cada linha contém `time`, `level`, `msg`, `seq`, `event` e os campos do evento. `seq` ordena os registros da execução e reinicia com o processo. `collector_id` e `batch_id` identificam um lote; os primeiros eventos de inicialização podem ocorrer antes da criação da identidade do motor. Os horários incluem o fuso do processo, normalmente UTC no container.

| Evento | Significado |
| --- | --- |
| `STARTING`, `SOCKET_READY`, `ICMP_READY`, `LIMITS` | Inicialização e limites configurados. |
| `CONNECTION_ACCEPTED`, `CONNECTION_REJECTED`, `CONNECTION_CLOSED` | Abertura, rejeição ou encerramento de sessão Java. |
| `CONFIG_RECEIVED`, `CONFIG_APPLIED`, `CONFIG_REJECTED`, `CONFIG_TIMEOUT`, `PROTOCOL_REJECTED` | Configuração e validação do protocolo, sem listar hosts. |
| `BATCH_CREATED` | Lote formado e colocado na fila, com quantidade de resultados e motivo. |
| `SEND_STARTED`, `SEND_COMPLETED`, `SEND_FAILED` | Início, retorno bem-sucedido do envio gRPC ou falha. `send_attempt` maior que 1 indica reenvio do mesmo lote. Envio concluído não comprova gravação no banco. |
| `ACK_RECEIVED`, `ACK_VALIDATED`, `ACK_REJECTED`, `ACK_TIMEOUT` | Recebimento, validação, rejeição ou ausência de confirmação no prazo. `ack_ms` mede envio até validação, incluindo persistência. |
| `BATCH_REMOVED` | Remoção do lote da fila persistente após ACK válido. |
| `BATCH_DROPPED` | Resultados descartados por limite de tamanho/idade da fila; inclui quantidade e motivo. |
| `QUEUE_STATUS` | Fotografia da fila a cada dez segundos; inclui resultados em formação, buffer do motor e descartes acumulados. |
| `SHUTDOWN_REQUESTED`, `ENGINE_STOPPED`, `SHUTDOWN_UNCONFIRMED`, `SHUTDOWN_COMPLETED`, `COLLECTOR_FAILED` | Encerramento, dados restantes ou falha do processo. |

`retained_batches` inclui o lote em voo; a fila persistente também informa `queue_bytes`. `in_flight_batch_id` identifica o lote em transmissão/espera de ACK (zero se não houver). Descartes anteriores à formação de lote aparecem somente no total agregado de `QUEUE_STATUS`, pois ainda não possuem ID de lote.

#### Rotação, persistência e limites

O volume Docker `collector_logs` preserva os arquivos ao recriar o container ou executar `docker compose down`. `down -v` remove também esse volume. A rotação padrão usa **100 MiB por arquivo, até dez arquivos incluindo o ativo**, eliminando o mais antigo. Ajuste no `.env` e recrie o serviço:

```dotenv
COLLECTOR_LOG_MAX_MIB=100
COLLECTOR_LOG_FILES=10
```

Fora do Compose, `COLLECTOR_LOG_PATH` permite mudar o caminho do arquivo; o diretório precisa ser gravável pelo usuário do coletor. O serviço systemd fornecido cria `/var/log/routiva` com o proprietário correto.

A escrita usa uma fila limitada em memória para não bloquear a coleta por lentidão do disco. Se a fila do logger lotar ou a escrita falhar, eventos podem ser perdidos: `LOG_EVENTS_DROPPED` e `LOG_WRITE_FAILED` são avisados na saída do processo, consultável com `docker compose logs collector`. Lacunas em `seq` podem indicar eventos perdidos. Falha ao abrir o arquivo na inicialização impede a subida. Encerramento normal drena a fila de logs; uma interrupção abrupta pode perder registros recentes. O arquivo não substitui os recibos do PostgreSQL nem permite recuperar resultados descartados.


### Usando o Nginx instalado no mesmo servidor

Se o Nginx já ocupa a porta 8080, configure no `.env`:

```dotenv
APP_BIND_ADDRESS=127.0.0.1
APP_PORT=8081
```

Mantenha o Nginx com `listen 8080` e `proxy_pass http://127.0.0.1:8081;`. Aplique as alterações:

```sh
docker compose up -d --build --wait
sudo nginx -t
sudo systemctl reload nginx
```

O acesso continua em `http://IP_DO_SERVIDOR:8080`. Nesse modo, a porta do contêiner só é publicada no loopback do servidor.

### Atualizar, acompanhar e parar

```sh
git pull --ff-only
docker compose up -d --build --wait
docker compose logs -f --tail=100 app
```

Atualizações da aplicação preservam o banco. Para parar a aplicação, use `docker compose stop app`; para remover os três contêineres preservando o banco, use `docker compose down`. Não use `down -v` se quiser manter os dados. Após mudar o `.env`, use `docker compose up -d` para recriar o contêiner com os novos valores; apenas `restart` não atualiza variáveis de ambiente.

## PostgreSQL em Docker

O Compose usa a imagem oficial `postgres:17-alpine`, expõe a porta apenas em `127.0.0.1` e mantém os dados no volume `postgres_data` do projeto. Só as credenciais do banco são passadas ao contêiner; as credenciais Zabbix ficam na aplicação.

```sh
docker compose ps
docker compose logs postgres
docker compose down
```

Parar/remover o contêiner com `down` preserva o volume e o histórico. `down -v` apaga o volume e todos os dados. Alterar usuário, senha ou nome do banco no `.env` não altera um banco já inicializado: as variáveis `POSTGRES_*` inicializam apenas um volume vazio. Em banco existente, faça a alteração no PostgreSQL e ajuste o `.env` de acordo.

O banco padrão passou a ser PostgreSQL; arquivos H2 de versões anteriores não são migrados automaticamente. H2 é usado somente nos testes automatizados.

## Conexão Zabbix

Integração com Zabbix 6.0 ou superior, com detecção automática da versão. Em 6.0/6.2 a sessão é enviada no campo JSON-RPC `auth`; em 6.4 ou superior, no cabeçalho Bearer. No Zabbix 6.0 a consulta usa `selectGroups`/`groups`; nas versões seguintes, `selectHostGroups`/`hostgroups`. A aplicação chama `user.login` com `ZABBIX_USERNAME` e `ZABBIX_PASSWORD`, mantém a sessão em memória e usa o identificador retornado para as consultas. Não é necessário gerar ou configurar token API. Quando a sessão expira, a aplicação tenta autenticar novamente uma vez por sincronização. No encerramento normal, chama `user.logout`.

O usuário precisa ter acesso de leitura aos hosts/grupos e permissão para usar a API. O cliente usa `host.get`, `selectHostGroups` e `selectInterfaces`. Coleta nome visível, identificador e IP da interface principal de agente, quando disponível, com fallback para outra interface. Inclui hosts habilitados; todos os grupos de cada host são preservados. Hosts sem IP válido aparecem em cinza e não são enviados para a coleta de ping. Interfaces configuradas somente por DNS precisam ter o IP preenchido.

O inventário é carregado ao iniciar e sincronizado a cada 60 segundos. Em falha de sincronização, mantém o último inventário e informa o problema no painel. Hosts removidos deixam de ser monitorados na próxima sincronização; seus registros permanecem até expirar a retenção. Uma coleta em andamento pode terminar após a remoção.

## Páginas e filtros

- `/hosts`: tabela de hosts, com uma linha por host e pesquisa pelo nome. Colunas: nome, IP, médias de latência das últimas 8 horas, 1 hora e 5 minutos, perdas nas últimas 8 horas, 1 hora e 5 minutos e status. A linha mantém as cores de saúde e a tabela permite rolagem horizontal em telas pequenas.
- `/grupos`: tabela de grupos, com nome, quantidade de hosts, latências, perdas, status e atualização. O nome do grupo é um link para seus hosts.
- `/`: abre a página de hosts.

Na página de grupos, clicar no nome do grupo abre `/hosts?groupId=ID`, exibindo apenas os membros daquele grupo. A página de hosts também oferece um seletor de grupos; essa seleção permanece ativa durante a pesquisa, o filtro de status e as atualizações automáticas. O vínculo usa o identificador do grupo, incluindo hosts que pertencem a vários grupos. Grupos removidos ou inexistentes mostram uma lista vazia, sem exibir hosts de outros grupos.

Cada página permite combinar pesquisa por nome e status de ping (todos, verde, amarelo, vermelho, cinza ou neutro). A pesquisa ignora maiúsculas/minúsculas e acentos. Os filtros são mantidos durante a atualização automática, e os resultados acompanham as mudanças de status. A URL reflete os filtros para permitir favoritos e compartilhamento. O botão “Limpar filtros” restaura a lista completa da página. Médias de grupo sempre consideram todos os membros, independentemente da pesquisa.

Clique no cabeçalho de qualquer coluna para ordenar; clique novamente para inverter crescente/decrescente. Latências, percentuais e quantidades usam valores numéricos, IPs usam ordem numérica e horários usam o instante real da coleta. Valores sem dados ficam no final em ambas as direções. A seta indica a coluna e a direção ativas. Pesquisa, filtros, atualização manual e automática preservam a ordenação, que também fica na URL.

## Coleta e apresentação da qualidade

A coleta usa **1 ping por segundo por host** (`PING_INTERVAL_MS=1000`) no processo Go, com um socket ICMP compartilhado e recepção assíncrona. O intervalo é contado pelo horário planejado; timeout não bloqueia o próximo envio. O padrão de timeout é 1500 ms. Valores explícitos no `.env` continuam prevalecendo.

Java sincroniza o inventário por gRPC, recebe lotes e confirma depois do commit. A fila SQLite limitada e o reenvio após reinícios separam o motor da latência do banco. Não há execução de comandos externos de ping. Timeouts são perdas; erros internos e tentativas puladas ficam fora do denominador. Detalhes, limites, métricas e evidências de teste estão em [Operação do coletor](docs/coletor-icmp.md).

Os dados originais continuam no PostgreSQL, com novas colunas opcionais para identidade, status e horários da tentativa. A limpeza horária remove os pings já agregados conforme a política de retenção. A capacidade do banco e das consultas agregadas não está certificada para 10.000 hosts.

As tabelas, colunas, filtros, ordenação e controles de atualização foram preservados. O cabeçalho permite atualizar agora ou escolher 5, 10, 15 ou 60 segundos, com preferência salva no navegador. Esse intervalo atualiza a tela; ele não muda o intervalo dos pings.

## Regras de perda de pacotes

A perda tem somente três níveis, aplicados às janelas móveis de **5 minutos, 1 hora e 8 horas**:

| Percentual real de perda | Classificação | Cor |
| --- | --- | --- |
| Até **0,33%**, inclusive | NORMAL | Verde |
| Acima de **0,33%** e abaixo de **1%** | ATENCAO | Amarelo |
| **1% ou mais**, inclusive | CRITICO | Vermelho |

O valor exato de 1% é crítico. A cor e o status usam a maior gravidade entre as três janelas. Nos grupos, vale o pior membro elegível, enquanto os percentuais apresentados usam os totais agregados de tentativas e perdas.

O cálculo é `perdidos / tentativas concluídas elegíveis × 100`. Timeout conta como perda; erro interno e lacuna de coleta não contam como perda nem entram no denominador. Sem tentativas elegíveis, aparece `—`. Os percentuais reais são sempre exibidos e os limites são comparados **sem arredondamento**. Por exemplo, 1 perda em 300 tentativas representa aproximadamente 0,3333% e já é atenção, mesmo que a tela mostre 0,33%.

Não existem mais regras especiais de perda por minuto, perdas consecutivas, recorrência, nível degradado ou espera de cinco minutos para recuperação. A classificação é recalculada pelos percentuais das janelas disponíveis. Uma janela histórica acima do limite continua mantendo o alerta até seu percentual baixar.

As regras de **latência permanecem**: abaixo de 15 ms é normal, de 15 a 20 ms é amarelo e acima de 20 ms é vermelho. A maior gravidade entre latência e perda determina a cor final. Hosts sem IP válido ou com incidente ICMP reconhecido no Zabbix ficam cinza e são excluídos das estatísticas dos grupos. Sem dados para classificação, o estado é neutro.

## Ajuste rápido no application.properties

Os dois limites que definem os três níveis estão em `src/main/resources/application.properties`:

```properties
# Limite superior inclusivo do nível normal.
monitor.loss.hour-normal-max-percent=0.33
# Limite inferior inclusivo do nível crítico.
monitor.loss.hour-critical-min-percent=1.0
```

Apesar do prefixo `hour-`, os dois valores se aplicam igualmente às janelas de **5 minutos, 1 hora e 8 horas**. Atenção é o intervalo entre esses limites. O limite normal deve ser maior ou igual a zero e menor que o crítico; o crítico deve ser no máximo 100. Configurações inválidas impedem a inicialização.

As demais propriedades `monitor.loss.*` controlam a coleta e o diagnóstico, sem criar outros níveis ou gatilhos de perda. Para ajustar a cadência de coleta, use `PING_INTERVAL_MS`.

A política de retenção usa as seguintes propriedades.

```properties
monitor.keep-raw=${PING_KEEP_RAW:no}
monitor.raw-retention-minutes=${PING_RAW_RETENTION_MINUTES:2880}
```

Valores no `.env` prevalecem sobre esses dois padrões. Para mudar regras no properties, reconstrua a imagem: `docker compose up -d --build --wait app`. Para alterar só o `.env`, recrie o serviço com `docker compose up -d app`.

### Agregação persistida e consultas dos indicadores

O coletor persiste temporariamente os lotes na fila SQLite. O app grava os resultados individuais em `ping_sample`, preservando os horários, status e limite de latência de cada tentativa. A cada 60 segundos, o agregador lê os novos IDs em páginas transacionais e atualiza `ping_minute`, rollups e alterações do painel. A ingestão não consulta nem atualiza resumos por lote.

O cursor bruto `raw_cursor_id` e a revisão de resumos `cursor_id` permanecem separados. Cada página atualiza os resumos e o progresso na mesma transação. Lotes podem contribuir para o mesmo minuto, e pings atrasados corrigem minutos anteriores. O agregador drena imediatamente o limite capturado, sem esperar um minuto entre páginas. A limpeza incremental preserva pings ainda não processados e não bloqueia o progresso.

As APIs consultam somente os resumos persistidos para o período e grupo solicitados, sem cache de indicadores ou publicação antecipada de todos os períodos. As séries são agrupadas diretamente no banco. As médias usam a soma de latências dividida pelo total de respostas. Os períodos terminam em minutos completos; o minuto em andamento não é apresentado.

A primeira execução agrega automaticamente o histórico bruto ainda disponível. As cinco tabelas antigas de checkpoints e limites por host são excluídas automaticamente na inicialização; os pings, resumos, progresso, recibos e configurações são preservados. A interface informa processamento pendente e o limite consolidado. Consulte [agregação por minuto, consistência, migração e operação](docs/agregacao-por-minuto.md).

### Log da agregação

O arquivo é `logs/indicators.log` localmente ou `/var/log/routiva/indicators.log` no Compose. Eventos de agregação: `MINUTE_BATCH_COMMITTED`, `MINUTE_AGGREGATION_COMPLETED` e `MINUTE_AGGREGATION_FAILED`. A limpeza incremental registra `RETENTION_BATCH_COMMITTED` (quantidades removidas e tempo por transação) ou `RETENTION_BATCH_FAILED` (nova tentativa no próximo ciclo). Cada lote informa cursor, limite confirmado, pings e resumos tratados. Não há logs por ping.

```sh
docker compose exec -T app tail -F /var/log/routiva/indicators.log
```

A rotação continua diária ou por tamanho, configurável pelas variáveis `INDICATORS_LOG_*`.

## Configurações no `.env`

| Variável | Padrão | Uso |
| --- | --- | --- |
| ZABBIX_URL | vazio | URL completa da API JSON-RPC |
| ZABBIX_USERNAME | vazio | Usuário do Zabbix |
| ZABBIX_PASSWORD | vazio | Senha do Zabbix |
| ZABBIX_SYNC_MS | 60000 | Intervalo de sincronização |
| POSTGRES_HOST | localhost | Endereço do banco |
| POSTGRES_PORT | 5432 | Porta do banco publicada pelo Compose |
| POSTGRES_DB | scriptping | Nome do banco |
| POSTGRES_USER | scriptping | Usuário do banco |
| POSTGRES_PASSWORD | obrigatório no Compose | Senha do banco |
| PING_INTERVAL_MS | 1000 | Intervalo de disparo das coletas |
| PING_TIMEOUT_MS | 1500 | Limite de espera por resposta |
| COLLECTOR_ADDRESS | unix:///run/routiva/collector.sock | Endpoint gRPC local do Go |
| INDICATORS_AGGREGATION_INTERVAL_MS | 60000 | Intervalo entre ciclos de agregação |
| INDICATORS_AGGREGATION_PAGE_SIZE | 10000 | Máximo de pings por transação de agregação |
| INDICATORS_LOG_PATH | logs/indicators.log | Caminho local; no Compose é fixado em /var/log/routiva/indicators.log |
| INDICATORS_LOG_MAX_FILE_SIZE | 10MB | Tamanho para rotação de cada arquivo |
| INDICATORS_LOG_MAX_HISTORY | 7 | Retenção dos arquivos arquivados, em dias |
| INDICATORS_LOG_TOTAL_SIZE_CAP | 100MB | Limite total dos arquivos arquivados; não inclui o ativo |
| PING_KEEP_RAW | no | Com yes, conserva os pings agregados pelo prazo configurado |
| PING_RAW_RETENTION_MINUTES | 2880 | Prazo desde a medição quando PING_KEEP_RAW=yes |
| SERVER_ADDRESS | 127.0.0.1 | Interface de escuta da aplicação |
| PORT | 8080 | Porta web no modo Java local |
| APP_BIND_ADDRESS | 0.0.0.0 | Interface publicada pelo Docker; use 127.0.0.1 com Nginx local |
| APP_PORT | 8080 | Porta do servidor publicada pelo contêiner Spring |

Os intervalos precisam ser positivos. O painel calcula o período solicitado a partir dos resumos no banco; a ingestão persiste os pings brutos; o processo em background os agrega a cada 60 segundos. A capacidade para inventários grandes depende de validação de carga. Não possui autenticação e escuta apenas localmente por padrão. Para acesso em rede, configure `SERVER_ADDRESS` e um proxy com autenticação e HTTPS conforme seu ambiente.

## Testes

```sh
mvn test -Dcollector.enabled=false
```

Para validar os controles de atualização no navegador com Node.js 18 ou superior (apenas para desenvolvimento):

```sh
node --test src/test/js/*.test.cjs
```

Esses testes verificam os quatro intervalos do painel, a atualização manual, a persistência da escolha e a recuperação após erros, além do polling de 10 segundos do detalhe, troca de período, descarte de respostas antigas e representação de perdas. Node.js não é necessário para executar a aplicação ou os contêineres.

Os testes Java usam H2 em memória e uma API Zabbix simulada. A agregação e as consultas também podem ser testadas em PostgreSQL isolado, conforme [o guia de validação](docs/agregacao-por-minuto.md). A cobertura inclui seis horas pendentes, reinício entre lotes, rollback, consumidores concorrentes, minutos divididos entre lotes, pings atrasados, limites históricos, média ponderada, proteção da retenção e consultas sem pings brutos ou checkpoints. Os testes da interface preservam filtros, paginação e sinalização de processamento pendente. A integração operacional ainda exige acesso ao Zabbix e conectividade ICMP.

Referências: [user.login](https://www.zabbix.com/documentation/current/en/manual/api/reference/user/login), [API Zabbix](https://www.zabbix.com/documentation/7.0/en/manual/api), [imagem oficial PostgreSQL](https://hub.docker.com/_/postgres).

### Disponibilidade

A página `/disponibilidade` oferece somente os períodos de 5 minutos, 1 hora, 8 horas, 24 horas e 48 horas. Os relatórios são calculados sob demanda, sem cache, a partir dos resumos persistidos e do limite de minutos completos consolidado. Os relatórios de 2, 4 e 12 horas foram removidos. As páginas de Hosts, Grupos de Hosts e detalhes individuais não estão mais disponíveis; os nomes na tabela de Disponibilidade são textos sem links. A API individual preservada aceita apenas 1, 8, 24 e 48 horas; o relatório de 5 minutos continua disponível nas APIs do dashboard com `minutes=5`. As APIs calculam os totais e séries a partir de `ping_minute`, sem consultar pings brutos.

Os cálculos ficam no backend: H = respostas dentro do limite, D = respostas acima dele, P = pings sem resposta; T = H + D + P. Disponibilidade técnica = 100 × (H + D) / T; operacional = 100 × H / T. Erros internos não entram no denominador. Sem amostras válidas, os percentuais são nulos (`SEM_DADOS`). O total usa contagens de todas as amostras, nunca médias dos percentuais das janelas.

O limite padrão é 20 ms e é definido nas configurações do aplicativo (maior que zero, até 60000 ms). A migração atribui 20 ms às amostras anteriores. Novas amostras guardam o limite enviado na configuração da tentativa, preservando o histórico após alterações. Não há nova coleta de ping. As consultas consideram o IP atual e a retenção disponível. Os gráficos agrupam em minutos fixos em todos os períodos, inclusive 48 horas. O minuto atual é excluído. As bordas são alinhadas ao minuto; minutos encerrados podem ser corrigidos por amostras atrasadas. Janelas vazias ou com apenas falhas internas têm valores nulos; janelas parcialmente coletadas usam somente amostras válidas e não implicam cobertura integral.

Perdas recebem marcadores vermelhos no gráfico de latência, mesmo quando a média está normal. Perda total interrompe a curva de latência; ausência de dados recebe marcador cinza. Clique nos gráficos ou use o controle de minutos com as setas para consultar contagens, percentuais e erros internos. A página informa separadamente o horário do cálculo e o da última medição, a retenção limitada e processamentos com mais de três minutos. Falhas de consulta preservam os valores visíveis.

API: `GET /api/hosts/{id}/availability?hours=24`, com totais, contagens, série temporal de 60 segundos, `version`, `evaluatedAt`, `lastSampleAt` e `retainedFrom`. Os pontos incluem `at`, `from`, `to`, `partial` e `provisional`; `metrics.errors` informa erros internos separados das perdas. A resposta usa `Cache-Control: no-store`. O limite global vem de `monitor.latency-limit-ms` (`PING_LATENCY_LIMIT_MS`, padrão 20 ms), sem ajuste por host. Cada amostra preserva o `latency_limit` vigente na coleta.


Detalhes de implementação, limites, migração e validação: [Agregação por minuto](docs/agregacao-por-minuto.md).

## Acesso e usuários

No primeiro acesso, abra `/login` e informe `admin`. A conta é criada sem senha.
O código de ativação aparece no console/log de inicialização (procure por
`Primeiro acesso: usuário admin`). Informe o código e cadastre uma senha de
12 a 128 caracteres, incluindo maiúscula, minúscula, número e caractere especial.
O código vale por 24 horas e é renovado ao reiniciar enquanto o admin ainda não
tiver senha. Após cadastrar a senha, reinícios preservam o cadastro.

Em **Configuração → Usuários**, administradores podem cadastrar e editar nome,
usuário e perfil. O nome na tabela abre o modal de edição; a busca por nome
ignora caixa e acentos. Novos usuários recebem um código exibido uma única vez
no modal, que deve ser entregue por um canal privado.

**Redefinir senha** exige confirmação, encerra as sessões do usuário e gera
um novo código de uso único, válido por 24 horas. No próximo login, o usuário
é direcionado ao cadastro de senha. Se o código expirar, um administrador deve
gerar outro pela mesma ação. O reset do próprio administrador também encerra
sua sessão: copie o código antes de fechar o modal.

- **Administrador:** acesso completo.
- **Usuário normal:** sem acesso às configurações ou importação de Access Points;
  mapas disponíveis apenas para visualização, sem criação, edição ou publicação.

O sistema impede a remoção do último perfil Administrador. Alterações de perfil
ou de nome de usuário invalidam as sessões anteriores. Senhas são armazenadas
com PBKDF2; sessões expiram após 30 minutos de inatividade.
Em instalações com HTTPS, configure `SESSION_COOKIE_SECURE=true`.

### Configuração individual de Access Points

A importação do Zabbix cadastra o AP com **Configuração pendente**, inclusive para
cadastros anteriores à configuração individual. Nome e IP continuam sincronizados
com o Zabbix. Na página do AP, em **Ações → Configuração**, configure fabricante, login, senha, porta API
e Ativo. O fabricante homologado nesta etapa é **MikroTik RouterOS 6.x**, usando
API sem TLS (porta padrão 8728) ou API com TLS (porta padrão 8729 e certificado
válido para o endereço IP). A opção de TLS também é individual por AP, inclusive
quando o equipamento usa uma porta personalizada.

Salvar com Ativo = Sim sempre testa a conexão e a versão antes de liberar a coleta.
Em caso de erro, os dados são salvos com **Falha na conexão** e a coleta fica bloqueada.
Ativo = Não salva como **Inativo**, sem conectar. Testar conexão sozinho não salva
nem ativa. Uma senha vazia na edição mantém a senha cadastrada. Mudanças no IP
exigem salvar novamente para revalidar a conexão.

Excluir AP remove somente seu cadastro e suas credenciais no Routiva. Não altera
nem exclui o host do Zabbix; ele volta a estar disponível para importação.
Configuração, testes e exclusão são restritos a administradores.

As senhas são criptografadas individualmente, sem credenciais globais ou perfis de
acesso. O arquivo interno de proteção é criado automaticamente em
`data/ap-secrets.key` (ou `AP_SECRETS_KEY_FILE`). No Compose, fica no volume
`app_data`, em `/var/lib/routiva/ap-secrets.key`. Preserve esse arquivo junto com
os backups do banco; ele é necessário para recuperar as senhas armazenadas.

### OLT e Clientes Fibra

Configure o fabricante **Datacom** e valide as credenciais SSH no cadastro do
host. Em **OLT → Importar**, selecione o host e abra seu painel para executar
**Escanear ONUs**. A consulta lê as ONUs provisionadas nas portas GPON pelo DmOS
e associa as VLANs de serviço configuradas nos service-ports. O identificador
combina a porta PON com o número da ONU.

O escaneamento usa comandos de consulta pelo SSH do host. MAC e potência RX
da ONU aparecem quando o equipamento fornece esses campos. Em OLTs grandes,
a leitura complementar de MAC e RX tem um limite de tempo. Uma falha de
inventário ou resposta vazia preserva os registros anteriores. Na primeira
leitura via SSH, registros antigos identificados pelo índice SNMP ficam como
**Não encontrada**, pois o índice SSH usa a porta e o número da ONU.

### Cadastro de Hosts

Administradores podem acessar **Configuração → Hosts** no menu (`/configuracao/hosts`) para criar e editar hosts no Zabbix.
O cadastro contém nome técnico, nome visível, templates, grupos, interface SNMP (IP ou DNS e
porta), versão SNMPv1/v2c, comunidade (incluindo macros como `{$SNMP_COMMUNITY}`) e estado ativo.
Os grupos e templates são consultados na integração configurada; é necessário pelo menos um grupo.

A entidade `ManagedHost` usa o ID do host no Zabbix. Nesta versão, o Zabbix é a fonte persistente
do cadastro, sem uma segunda cópia no banco local. A lista inclui hosts ativos e inativos que o
usuário da integração pode editar, independentemente dos filtros do inventário de monitoramento.
Criar ou editar exige permissões de escrita na API do Zabbix. O app só informa sucesso após a
confirmação da API; falhas de comunicação não são repetidas automaticamente. Se o resultado for
incerto, atualize a lista antes de tentar novamente.

A edição altera a interface SNMP principal e preserva outras interfaces e propriedades fora do
formulário. Templates removidos são desvinculados, sem solicitar a limpeza de itens/histórico.
Alterações de configuração detectadas desde a abertura do formulário exigem atualizar a lista.
Hosts descobertos e hosts cuja interface SNMP principal usa v3 são exibidos, mas sua edição
continua no Zabbix. A exclusão está disponível no modal de edição e exige confirmação explícita; a configuração de credenciais SNMPv3 não faz parte desta versão.

A tabela de Hosts mostra nome visível, itens monitorados, triggers monitoradas, IP da interface,
templates vinculados, status e disponibilidade SNMP. As contagens usam os filtros `monitored`
da API: itens habilitados em hosts ativos e triggers habilitadas com itens habilitados em hosts
ativos. A disponibilidade vem da interface SNMP principal: desconhecida, disponível ou
indisponível; hosts inativos e ausência de interface são indicados separadamente. As colunas
permitem ordenação, com comparação numérica de IPv4 e IPv6 e endereços ausentes ao final.

O modal de Hosts organiza Identificação, Associação e Interface SNMP em seções com campos
verticais, cabeçalho e rodapé fixos. Alterações pendentes exigem confirmação antes de fechar.
A exclusão usa `host.delete`, exige perfil administrador, proteção CSRF, confirmação explícita
e a revisão atual do cadastro. Recusas ou falhas sem confirmação não repetem a exclusão.

### Backup de equipamentos

O menu **Backup** está disponível para administradores. Em **Configurações**, selecione
os hosts cadastrados e a retenção por host. Em **Novo backup**, escolha um host
com autenticação validada e clique em **Backup** para iniciar a coleta em segundo
plano. A tela mostra o progresso e eventuais falhas. O histórico e os arquivos são
armazenados no PostgreSQL. Preserve a chave `ap.secrets-key-file` (ou
`AP_SECRETS_KEY_FILE` no Docker) junto ao backup do banco para recuperar os arquivos.

#### Receber backups Digistar no próprio TraceOne

O Compose principal sobe o serviço `tftp` e compartilha o volume de recebimento
com o `app`. O serviço aceita uploads com o nome gerado pelo TraceOne. O app
valida o TAR, remove o arquivo temporário e armazena o backup criptografado no
PostgreSQL. Sem `BACKUP_TFTP_HOST`, o TFTP escuta apenas em loopback e o app
mantém a coleta Digistar indisponível.

1. Em produção Linux, defina `BACKUP_TFTP_HOST` no `.env` com um IPv4 configurado
   no servidor e alcançável pelas OLTs.
2. Para usar um diretório do servidor em vez do volume Docker, defina
   `BACKUP_TFTP_DIRECTORY` com o caminho absoluto e prepare a pasta. Por exemplo,
   use `sudo install -d -m 0700 -o 10001 -g 10001 /srv/traceone/tftp`.
3. No firewall do servidor, permita UDP/69 e UDP/40000–40015 no IPv4 de
   gerência, somente a partir dos endereços das OLTs autorizadas. A porta
   69 desse endereço deve estar livre.
4. Execute `docker compose up -d --build`. Se estiver migrando do Compose
   complementar, remova `compose.digistar.yaml` de `COMPOSE_FILE` ou dos
   argumentos do comando. Para manter a pasta antiga, defina
   `BACKUP_TFTP_DIRECTORY` com o caminho que a implantação já utiliza.
5. Configure a autenticação de um host Digistar e selecione-o em **Backup →
   Novo backup**. Clique em **Backup**. Confira se o `.tar` aparece no
   histórico e pode ser baixado.

Para uma instalação que usa um TFTP externo, configure o endereço visto pela
OLT e compartilhe a pasta de recebimento com o app. No Compose, ajuste
`BACKUP_TFTP_BIND_HOST=127.0.0.1` para manter o serviço integrado em loopback.
