# PhotoSync Server

Сервер для синхронизации фото и видео с Android-устройств.

## Требования

- Go 1.21 или выше
- GCC (для компиляции SQLite драйвера)

## Сборка

```bash
cd photosync-server
go build
```

На Windows:
```bash
go build -o photosync-server.exe
```

## Запуск

```bash
./photosync-server
```

На Windows:
```bash
photosync-server.exe
```

При первом запуске сервер:
1. Создаст папку `photos` для хранения файлов
2. Создаст базу данных `photosync.db`
3. Сгенерирует API-ключ и сохранит в `api_key.txt`

Вывод при запуске:
```
PhotoSync Server v1.0.0
Storage: ./photos
Database: ./photosync.db
API Key: <ваш_ключ> (saved to ./api_key.txt)
Server listening on :8743
```

## API Endpoints

### GET /api/health
Проверка работоспособности сервера.

```bash
curl http://localhost:8743/api/health
```

Ответ:
```json
{"status": "ok", "version": "1.0.0"}
```

### POST /api/auth/verify
Проверка API-ключа.

```bash
curl -X POST http://localhost:8743/api/auth/verify \
  -H "X-API-Key: ваш_ключ"
```

Ответ:
```json
{"valid": true}
```

### POST /api/sync/check
Проверка, какие файлы нужно загрузить.

```bash
curl -X POST http://localhost:8743/api/sync/check \
  -H "X-API-Key: ваш_ключ" \
  -H "Content-Type: application/json" \
  -d '{"hashes": ["abc123def456...", "789ghi012jkl..."]}'
```

Ответ:
```json
{
  "missing": ["abc123def456..."],
  "deletable": ["старый_хеш..."]
}
```

### POST /api/upload
Загрузка файла.

```bash
curl -X POST http://localhost:8743/api/upload \
  -H "X-API-Key: ваш_ключ" \
  -F "file=@/path/to/photo.jpg" \
  -F "hash=sha256_хеш_файла" \
  -F "filename=photo.jpg" \
  -F "created_at=2025-01-15T14:30:22Z"
```

Ответ:
```json
{
  "success": true,
  "server_path": "2025/01/20250115_143022_abc12345.jpg"
}
```

## Конфигурация

Параметры сервера задаются в `config.go`:

| Параметр | Значение | Описание |
|----------|----------|----------|
| ServerPort | 8743 | Порт сервера |
| PhotosDir | ./photos | Папка для хранения файлов |
| DatabasePath | ./photosync.db | Путь к базе данных |
| ApiKeyFile | ./api_key.txt | Файл с API-ключом |
| MaxFileSizeMB | 500 | Максимальный размер файла (МБ) |
| DaysBeforeDelete | 14 | Дней до возможного удаления с телефона |
| RateLimitPerMin | 100 | Лимит запросов в минуту с одного IP |

## Структура хранения файлов

Файлы сохраняются по пути:
```
photos/YYYY/MM/YYYYMMDD_HHMMSS_<8 символов хеша>.<расширение>
```

Пример: `photos/2025/01/20250115_143022_a1b2c3d4.jpg`

## Поддерживаемые форматы

Изображения: `.jpg`, `.jpeg`, `.png`, `.gif`, `.webp`, `.heic`

Видео: `.mp4`, `.mov`, `.avi`, `.mkv`, `.3gp`

## Безопасность

- Все endpoints кроме `/api/health` требуют заголовок `X-API-Key`
- Rate limiting: 100 запросов в минуту с одного IP
- Максимальный размер запроса: 500 MB
- Валидация расширений файлов
- Защита от path traversal атак
