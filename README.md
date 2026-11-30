# LinkSQL Studio 4.1.0 — SQL Studio multibanco

LinkSQL é uma aplicação desktop Java 17 para explorar bancos de dados e executar consultas SQL nativas ou federadas entre MySQL, Oracle, PostgreSQL, SQL Server e Firebird. Funciona localmente no Windows, sem Docker, WSL ou servidor intermediário.

## Versões atuais

- LinkSQL Studio **4.1.0**.
- LinkSQL JDBC **0.7**, distribuído separadamente e homologado com SantySQL 5.5.0 em consultas federadas MySQL.
- Apache Calcite continua sendo o motor federado padrão. DuckDB é uma alternativa para consultas MySQL elegíveis, com área de trabalho local isolada, transferência incremental por streaming e Appender. A opção automática seleciona DuckDB em cenários elegíveis com pelo menos quatro origens.
- Para uma máquina de 4 GB, a configuração homologada foi DuckDB com 768 MB e uma thread. O limite de memória do DuckDB não equivale ao consumo total do processo.

## Inicialização e distribuição no Windows

Requisitos de desenvolvimento: JDK 17+, Maven e acesso JDBC às bases. Para gerar portátil e instalador, utilize JDK 21 e WiX 3 no PATH.

```powershell
mvn clean compile exec:java
.\distribuicao\gerar-windows.ps1
.\ferramentas\gerar-linksql-jdbc.ps1
```

O portátil inclui o runtime Java. O instalador exige WiX compatível. Os pacotes não incluem credenciais ou conexões particulares. Consulte o [guia de distribuição](documentacao/07-distribuicao-windows.md).

## Documentação

- [Índice da documentação](documentacao/00-indice.md)
- [Fluxos e motor SQL](documentacao/04-fluxos-e-motor-sql.md)
- [Histórico de versões](CHANGELOG.md)

## Armazenamento local

- Conexões: `%USERPROFILE%\.linksql\config\connections.json`.
- Credenciais DPAPI: `%USERPROFILE%\.linksql\config\credentials.dpapi.json`, vinculadas ao usuário Windows.
- Sessão: `%USERPROFILE%\.linksql\sql-session.json`.
- Histórico e favoritos: `%USERPROFILE%\.linksql\sql-history.txt` e `sql-favorites.txt`.
- Diagnóstico JDBC: `%USERPROFILE%\.linksql\logs\jdbc-desempenho.log`.

Não publique senhas, credenciais ou dados de clientes no Git. Preserve uma cópia dos perfis e da versão anterior antes de atualizar. A migração histórica de .santysql-studio permanece compatível.

## Validação

```powershell
.\testes\testar-core.bat
```

Os workflows incluem regressões de grande volume e integração JDBC com MySQL 5.7. A geração do instalador também verifica o idioma do MSI interno. As consultas de produção devem ser homologadas com os dados e a rede do ambiente real.
