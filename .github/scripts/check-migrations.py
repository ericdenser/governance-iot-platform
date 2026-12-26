#!/usr/bin/env python3
# A migration may only add: after make rollback, the previous version runs on the database the newer one changed.
# One that really has to break says so in the file, "-- no-rollback: <reason>", and make deploy then asks before going on.
#
#   check-migrations.py [file.sql ...]    without files, every migration of the repository after the rule

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
# Already applied everywhere when the rule was made
LAST_BEFORE_THE_RULE = 14
MARK = re.compile(r"^-- no-rollback: \S.{9,}", re.M)
NAME = r'(?:ONLY\s+)?(?:IF\s+(?:NOT\s+)?EXISTS\s+)?((?:"[^"]+"|\w+)(?:\.(?:"[^"]+"|\w+))?)'


def clean(sql):
    sql = re.sub(r"/\*.*?\*/", " ", sql, flags=re.S)
    # Text between quotes is data, and a comment may have a quote in it: both in one pass
    return re.sub(r"--[^\n]*|'(?:[^']|'')*'", lambda m: " " if m.group().startswith("--") else "''", sql)


def clauses(text):
    """Splits on the commas that are outside parentheses."""
    depth, part, parts = 0, "", []
    for c in text:
        depth += (c == "(") - (c == ")")
        if c == "," and depth == 0:
            parts.append(part)
            part = ""
        else:
            part += c
    return [p.strip() for p in parts + [part]]


def alter_table(clause):
    if re.match(r"RENAME\b", clause, re.I):
        return "RENAME: a versão anterior procura o nome antigo"
    if re.match(r"DROP\s+CONSTRAINT\b", clause, re.I):
        return None
    if re.match(r"DROP\b", clause, re.I):
        return "DROP: a versão anterior ainda usa a coluna"
    column = re.match(r"ALTER\s+(?:COLUMN\s+)?(?:\"[^\"]+\"|\w+)\s+(.*)", clause, re.I | re.S)
    if column:
        change = column.group(1)
        if re.match(r"SET\s+NOT\s+NULL", change, re.I):
            return "SET NOT NULL: a versão anterior pode não preencher a coluna"
        if re.match(r"DROP\s+(?!NOT\s+NULL)", change, re.I):
            return "DROP: a versão anterior conta com o que a coluna tinha"
        kind = re.match(r"(?:SET\s+DATA\s+)?TYPE\s+(.*)", change, re.I | re.S)
        # A longer text is the common case and harms nobody
        if kind and not re.match(r"(varchar|character\s+varying)\s*\(\d+\)\s*$|text\s*$", kind.group(1), re.I):
            return "TYPE: a versão anterior espera o tipo antigo"
        return None
    if re.match(r"ADD\s+(CONSTRAINT|UNIQUE|CHECK|FOREIGN|PRIMARY|EXCLUDE)\b", clause, re.I):
        return "restrição nova em tabela que já existe: pode recusar o que a versão anterior grava"
    if re.match(r"ADD\b", clause, re.I) and re.search(r"\bNOT\s+NULL\b|\bPRIMARY\s+KEY\b", clause, re.I) \
            and not re.search(r"\bDEFAULT\b|\bGENERATED\b|\b(big|small)?serial\b", clause, re.I):
        return "coluna obrigatória sem DEFAULT: a versão anterior não sabe preencher"
    return None


def problems(sql):
    if MARK.search(sql):
        return []
    text, found = clean(sql), []
    created = {n.lower() for n in re.findall(r"\bCREATE\s+TABLE\s+" + NAME, text, re.I)}
    if re.search(r"\bEXECUTE\s+(format|'')", text, re.I):
        found.append("EXECUTE: o comando é montado na hora e não dá para conferir")
    for statement in (s.strip() for s in text.split(";")):
        table = re.search(r"\bALTER\s+TABLE\s+" + NAME + r"\s+(.*)", statement, re.I | re.S)
        if table:
            if table.group(1).lower() not in created:
                found += filter(None, map(alter_table, clauses(table.group(2))))
            continue
        index = re.search(r"\bCREATE\s+UNIQUE\s+INDEX\b.*?\bON\s+" + NAME, statement, re.I | re.S)
        if index and index.group(1).lower() not in created:
            found.append("índice único em tabela que já existe: pode recusar o que a versão anterior grava")
        for word in re.findall(r"\b(DROP\s+(?!INDEX\b)\w+|TRUNCATE|DELETE\s+FROM|RENAME)\b", statement, re.I):
            found.append(f"{' '.join(word.upper().split())}: a versão anterior ainda conta com isso")
    return found


def after_the_rule():
    for f in sorted(ROOT.glob("*-layer/**/src/main/resources/db/migration/V*.sql")):
        number = re.match(r"V(\d+)", f.name)
        if int(number.group(1)) > LAST_BEFORE_THE_RULE:
            yield f


def main():
    files = [pathlib.Path(a) for a in sys.argv[1:]] or list(after_the_rule())
    bad = 0
    for f in files:
        for p in problems(f.read_text()):
            print(f"{f.name}: {p}")
            bad += 1
    if bad:
        print("\nUma migration só pode acrescentar, para o make rollback funcionar. Divida em duas versões (primeiro acrescenta,\n"
              "e só apaga quando a anterior já não usar) ou escreva no arquivo: -- no-rollback: <motivo>")
        return 1
    print(f"{len(files)} migration(s) conferida(s): a versão anterior continua funcionando")
    return 0


if __name__ == "__main__":
    sys.exit(main())
