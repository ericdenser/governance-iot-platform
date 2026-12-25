-- Request that asked for the command, the same id written in the logs
ALTER TABLE command_record ADD COLUMN trace varchar(64);
