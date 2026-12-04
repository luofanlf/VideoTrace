#!/usr/bin/env python3
"""Create separate conversation tasks sharing the frozen course, in a disposable evaluation database."""
import argparse
import json
from pathlib import Path
import re
import subprocess


TABLE_FIELDS = {
    'parse_chapter': 'chapter_index,start_seconds,end_seconds,title,summary,keywords',
    'parse_timeline': 'generation,seq,start_seconds,end_seconds,text,src',
    'parse_evidence': 'evidence_id,entry_order,source,start_seconds,end_seconds,frame_index,evidence_text',
    'parse_chapter_section': 'chapter_index,section_index,evidence_id,section_text',
}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--compose-dir', type=Path, required=True)
    p.add_argument('--project-name', required=True)
    p.add_argument('--source-task', type=int, required=True)
    p.add_argument('--out', type=Path, required=True)
    args = p.parse_args()
    if args.source_task < 1 or not re.fullmatch(r'vt-rag-eval-memory-[a-z0-9-]+', args.project_name):
        p.error('Use a dedicated vt-rag-eval-memory-* stack and a positive source task ID')
    cmd = ['docker', 'compose', '-p', args.project_name, 'exec', '-T', 'mysql', 'sh', '-c',
           'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --default-character-set=utf8mb4 -N -u videotrace videotrace']

    def sql(query):
        return subprocess.check_output(cmd, cwd=args.compose_dir, input=query, text=True).strip()

    source = args.source_task
    verified = sql(f"""SELECT COUNT(*) FROM parse_task WHERE id={source} AND parse_version='caption-30s-v1'
        AND generation=1 AND status='SUCCEEDED' AND chapter_count=3
        AND (SELECT COUNT(*) FROM parse_timeline WHERE task_id={source} AND generation=1)=66
        AND (SELECT COUNT(*) FROM parse_evidence WHERE task_id={source} AND evidence_id='F0' AND start_seconds=139)=1""")
    if verified != '1':
        p.error('First import the frozen caption task and attach its verified visual fixture')
    names = [f'M{i:02}' for i in range(1, 11)] + ['no-history', 'no-evidence', 'long-summary', 'long-control']
    tasks = {}
    for name in names:
        version = 'memory-study-' + name
        existing = sql(f"SELECT id FROM parse_task WHERE parse_version='{version}'")
        if not existing:
            commands = ['START TRANSACTION',
                        'INSERT INTO parse_task(media_id,identifier,parse_version,pipeline,status,generation,timeline,chapter_count,finished_at) '
                        f"SELECT media_id,identifier,'{version}',pipeline,status,generation,timeline,chapter_count,finished_at FROM parse_task WHERE id={source}",
                        'SET @copy=LAST_INSERT_ID()']
            for table, fields in TABLE_FIELDS.items():
                commands.append(f'INSERT INTO {table}(task_id,{fields}) SELECT @copy,{fields} FROM {table} WHERE task_id={source}')
            commands.extend(['COMMIT', 'SELECT @copy'])
            existing = sql(';'.join(commands) + ';')
        tasks[name] = int(existing)
    args.out.write_text(json.dumps(tasks, indent=2) + '\n')


if __name__ == '__main__':
    main()
