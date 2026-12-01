-- REQ-226 STT가 표기를 바꾸기 전 원문. text와 같으면 NULL. 작성자 수정과 비교해 용어를 쌓을 때만 쓴다 (REQ-227)
ALTER TABLE transcript_lines ADD COLUMN raw_text TEXT;
