"""Initialize local Compose settings without replacing existing credentials."""
from pathlib import Path
import os
import secrets

path = Path(__file__).resolve().parents[1] / '.env'
existing = path.read_text(encoding='utf-8') if path.exists() else ''
keys = {line.partition('=')[0].strip() for line in existing.splitlines()
        if '=' in line and line.partition('=')[2].strip()}
new = {}
for key in ['DB_PASSWORD', 'AUDIT_ADMIN_PASSWORD']:
    if key not in keys:
        new[key] = secrets.token_urlsafe(24)
if new:
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600), 'a') as output:
        if existing and not existing.endswith('\n'):
            output.write('\n')
        for key, value in new.items():
            output.write(f'{key}={value}\n')
if 'AUDIT_ADMIN_PASSWORD' in new:
    print('First-start username: admin')
    print('First-start password:', new['AUDIT_ADMIN_PASSWORD'])
    print('Store it privately. Existing accounts keep their current password.')
else:
    print('Existing settings preserved. Sign in with your current admin password.')
