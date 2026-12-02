terraform {
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.0"
    }
  }
}

variable "endpoint" {
  type    = string
  default = "http://127.0.0.1:8080"
}

provider "aws" {
  region                      = "us-east-1"
  access_key                  = "test" # any value, Statehelm runs in DEV_BYPASS
  secret_key                  = "test"
  skip_credentials_validation = true
  skip_requesting_account_id  = true
  skip_metadata_api_check     = true
  skip_region_validation      = true
  endpoints {
    stepfunctions = var.endpoint
  }
}

resource "aws_sfn_state_machine" "hello" {
  name     = "tf-hello"
  role_arn = "arn:aws:iam::123456789012:role/statehelm-test-role"
  definition = jsonencode({
    Comment = "Terraform smoke test"
    StartAt = "Greet"
    States = {
      Greet = {
        Type   = "Pass"
        Result = { greeting = "hello from terraform" }
        Next   = "Done"
      }
      Done = { Type = "Succeed" }
    }
  })
}

output "state_machine_arn" {
  value = aws_sfn_state_machine.hello.arn
}
